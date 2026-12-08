package e2e

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"math"
	"sync"
	"sync/atomic"
)

const (
	E2EKeySize      = 32
	E2ERandomSize   = 16
	E2EIVPrefixSize = 4
	GCMNonceSize    = 12
	GCMTagSize      = 16

	dirClientToNode byte = 1
	dirNodeToClient byte = 2
)

var (
	transcriptDomain     = []byte("graffiti-e2e-v2\x00")
	keyInfoDomain        = []byte("graffiti-e2e-v1-keys\x00")
	mojangServerIDDomain = []byte("graffiti-mojang-v1\x00")
)

const (
	defaultOuterProtoVersion uint16 = 6
	defaultOuterEncryptedMsg uint8  = 29
)

// DeriveMojangServerID детерминированно вычисляет Mojang serverId из E2E-транскрипта,
// не позволяя узлу или релею подсунуть serverId от другого сервера/узла.
func DeriveMojangServerID(transcript []byte) string {
	h := sha256.New()
	h.Write(mojangServerIDDomain)
	h.Write(transcript)
	sum := h.Sum(nil)
	return hex.EncodeToString(sum[:16])
}

// HandshakeTranscript собирает канонический бинарный транскрипт рукопожатия для подписи Ed25519,
// включая согласованные версии протокола (защита от downgrade v6 -> v5).
func HandshakeTranscript(
	nodePub, clientEcdhPub, clientRandom, serverEcdhPub, serverRandom []byte,
	roomCode string,
	clientMinVer, clientMaxVer, selectedVer uint16,
) []byte {
	codeBytes := []byte(roomCode)
	out := make([]byte, 0, len(transcriptDomain)+ed25519.PublicKeySize+E2EKeySize*2+E2ERandomSize*2+2+len(codeBytes)+6)
	out = append(out, transcriptDomain...)
	out = append(out, nodePub...)
	out = append(out, clientEcdhPub...)
	out = append(out, clientRandom...)
	out = append(out, serverEcdhPub...)
	out = append(out, serverRandom...)
	var lenBuf [2]byte
	binary.BigEndian.PutUint16(lenBuf[:], uint16(len(codeBytes)))
	out = append(out, lenBuf[:]...)
	out = append(out, codeBytes...)
	var verBuf [6]byte
	binary.BigEndian.PutUint16(verBuf[0:2], clientMinVer)
	binary.BigEndian.PutUint16(verBuf[2:4], clientMaxVer)
	binary.BigEndian.PutUint16(verBuf[4:6], selectedVer)
	out = append(out, verBuf[:]...)
	return out
}

func buildKeyInfo(nodePub, clientEcdhPub, serverEcdhPub []byte, roomCode string) []byte {
	codeBytes := []byte(roomCode)
	out := make([]byte, 0, len(keyInfoDomain)+ed25519.PublicKeySize+E2EKeySize*2+2+len(codeBytes))
	out = append(out, keyInfoDomain...)
	out = append(out, nodePub...)
	out = append(out, clientEcdhPub...)
	out = append(out, serverEcdhPub...)
	var lenBuf [2]byte
	binary.BigEndian.PutUint16(lenBuf[:], uint16(len(codeBytes)))
	out = append(out, lenBuf[:]...)
	out = append(out, codeBytes...)
	return out
}

// hkdfSHA256 реализует RFC 5869 без внешних зависимостей.
func hkdfSHA256(salt, ikm, info []byte, outLen int) []byte {
	extract := hmac.New(sha256.New, salt)
	extract.Write(ikm)
	prk := extract.Sum(nil)
	defer clear(prk)

	okm := make([]byte, outLen)
	var prev []byte
	offset := 0
	for counter := byte(1); offset < outLen; counter++ {
		exp := hmac.New(sha256.New, prk)
		exp.Write(prev)
		exp.Write(info)
		exp.Write([]byte{counter})
		next := exp.Sum(nil)
		clear(prev)
		prev = next
		n := copy(okm[offset:], prev)
		offset += n
	}
	clear(prev)
	return okm
}

// Session выполняет шифрование/расшифровку кадров E2E-сессии поверх AES-256-GCM.
type Session struct {
	sendAEAD       cipher.AEAD
	recvAEAD       cipher.AEAD
	sendIV         [E2EIVPrefixSize]byte
	recvIV         [E2EIVPrefixSize]byte
	sendDir        byte
	recvDir        byte
	outerProtoVer  atomic.Uint32
	mojangServerID string

	sendMu  sync.Mutex
	sendSeq uint64

	recvMu  sync.Mutex
	recvSeq uint64
}

// SetOuterProtoVersion задаёт версию протокола, используемую по умолчанию в Seal/Open.
func (s *Session) SetOuterProtoVersion(ver uint16) {
	if ver == 0 {
		return
	}
	s.outerProtoVer.Store(uint32(ver))
}

// MojangServerID возвращает serverId для Mojang joinServer/hasJoined, привязанный к транскрипту рукопожатия.
func (s *Session) MojangServerID() string {
	return s.mojangServerID
}

func newSessionFromSharedSecret(
	isServer bool,
	sharedSecret []byte,
	nodePub, clientEcdhPub, clientRandom, serverEcdhPub, serverRandom []byte,
	roomCode string,
	clientMinVer, clientMaxVer, selectedVer uint16,
) (*Session, error) {
	defer clear(sharedSecret)
	if isAllZero(sharedSecret) {
		return nil, errors.New("invalid X25519 shared secret")
	}
	saltHash := sha256.New()
	saltHash.Write(clientRandom)
	saltHash.Write(serverRandom)
	salt := saltHash.Sum(nil)
	defer clear(salt)

	info := buildKeyInfo(nodePub, clientEcdhPub, serverEcdhPub, roomCode)
	okm := hkdfSHA256(salt, sharedSecret, info, 72)
	defer clear(okm)

	c2nKey := okm[0:32]
	n2cKey := okm[32:64]
	c2nIV := okm[64:68]
	n2cIV := okm[68:72]

	c2nBlock, err := aes.NewCipher(c2nKey)
	if err != nil {
		return nil, err
	}
	c2nAEAD, err := cipher.NewGCM(c2nBlock)
	if err != nil {
		return nil, err
	}
	n2cBlock, err := aes.NewCipher(n2cKey)
	if err != nil {
		return nil, err
	}
	n2cAEAD, err := cipher.NewGCM(n2cBlock)
	if err != nil {
		return nil, err
	}

	transcript := HandshakeTranscript(
		nodePub, clientEcdhPub, clientRandom, serverEcdhPub, serverRandom,
		roomCode, clientMinVer, clientMaxVer, selectedVer,
	)
	s := &Session{
		sendSeq:        1,
		recvSeq:        1,
		mojangServerID: DeriveMojangServerID(transcript),
	}
	initialVer := selectedVer
	if initialVer == 0 {
		initialVer = defaultOuterProtoVersion
	}
	s.outerProtoVer.Store(uint32(initialVer))
	if isServer {
		s.sendAEAD = n2cAEAD
		s.recvAEAD = c2nAEAD
		copy(s.sendIV[:], n2cIV)
		copy(s.recvIV[:], c2nIV)
		s.sendDir = dirNodeToClient
		s.recvDir = dirClientToNode
	} else {
		s.sendAEAD = c2nAEAD
		s.recvAEAD = n2cAEAD
		copy(s.sendIV[:], c2nIV)
		copy(s.recvIV[:], n2cIV)
		s.sendDir = dirClientToNode
		s.recvDir = dirNodeToClient
	}
	return s, nil
}

// AcceptHandshake выполняет серверную сторону X25519 + Ed25519 рукопожатия E2E.
func AcceptHandshake(
	id *Identity,
	clientEcdhPub, clientRandom []byte,
	roomCode string,
	clientMinVer, clientMaxVer, selectedVer uint16,
) (
	sess *Session,
	serverEcdhPub []byte,
	serverRandom []byte,
	sig []byte,
	err error,
) {
	if id == nil {
		return nil, nil, nil, nil, errors.New("missing node identity")
	}
	if len(clientEcdhPub) != E2EKeySize {
		return nil, nil, nil, nil, fmt.Errorf("invalid client ECDH public key length: %d", len(clientEcdhPub))
	}
	if len(clientRandom) != E2ERandomSize {
		return nil, nil, nil, nil, fmt.Errorf("invalid client random length: %d", len(clientRandom))
	}

	curve := ecdh.X25519()
	peerPub, err := curve.NewPublicKey(clientEcdhPub)
	if err != nil {
		return nil, nil, nil, nil, fmt.Errorf("parse client X25519 public key: %w", err)
	}
	serverPriv, err := curve.GenerateKey(rand.Reader)
	if err != nil {
		return nil, nil, nil, nil, fmt.Errorf("generate server X25519 key: %w", err)
	}
	shared, err := serverPriv.ECDH(peerPub)
	if err != nil {
		return nil, nil, nil, nil, fmt.Errorf("ECDH failed: %w", err)
	}
	defer clear(shared)

	serverRandom = make([]byte, E2ERandomSize)
	if _, err := io.ReadFull(rand.Reader, serverRandom); err != nil {
		return nil, nil, nil, nil, err
	}
	serverEcdhPub = serverPriv.PublicKey().Bytes()

	transcript := HandshakeTranscript(
		id.PubKey, clientEcdhPub, clientRandom, serverEcdhPub, serverRandom,
		roomCode, clientMinVer, clientMaxVer, selectedVer,
	)
	sig = id.Sign(transcript)

	sess, err = newSessionFromSharedSecret(
		true, shared, id.PubKey, clientEcdhPub, clientRandom, serverEcdhPub, serverRandom,
		roomCode, clientMinVer, clientMaxVer, selectedVer,
	)
	if err != nil {
		return nil, nil, nil, nil, err
	}
	return sess, serverEcdhPub, serverRandom, sig, nil
}

// ClientInitiator хранит состояние клиентской части X25519 до получения ответа сервера.
type ClientInitiator struct {
	priv          *ecdh.PrivateKey
	ClientEcdhPub []byte
	ClientRandom  []byte
	RoomCode      string
	ClientMinVer  uint16
	ClientMaxVer  uint16
}

// NewClientInitiator генерирует одноразовый ключ X25519 и clientRandom для MsgE2EInit с диапазоном версий [5..6].
func NewClientInitiator(roomCode string) (*ClientInitiator, error) {
	return NewClientInitiatorWithVersions(roomCode, 5, defaultOuterProtoVersion)
}

// NewClientInitiatorWithVersions генерирует клиентский инициатор с явным диапазоном версий протокола.
func NewClientInitiatorWithVersions(roomCode string, minVer, maxVer uint16) (*ClientInitiator, error) {
	priv, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return nil, err
	}
	rnd := make([]byte, E2ERandomSize)
	if _, err := io.ReadFull(rand.Reader, rnd); err != nil {
		return nil, err
	}
	return &ClientInitiator{
		priv:          priv,
		ClientEcdhPub: priv.PublicKey().Bytes(),
		ClientRandom:  rnd,
		RoomCode:      roomCode,
		ClientMinVer:  minVer,
		ClientMaxVer:  maxVer,
	}, nil
}

// Complete проверяет подпись узла Ed25519 (включая согласованную версию) и завершает выработку E2E-сессии.
func (ci *ClientInitiator) Complete(nodePub, serverEcdhPub, serverRandom, sig []byte, selectedVer uint16) (*Session, error) {
	if len(serverEcdhPub) != E2EKeySize || len(serverRandom) != E2ERandomSize {
		return nil, errors.New("invalid server E2E parameters")
	}
	transcript := HandshakeTranscript(
		nodePub, ci.ClientEcdhPub, ci.ClientRandom, serverEcdhPub, serverRandom,
		ci.RoomCode, ci.ClientMinVer, ci.ClientMaxVer, selectedVer,
	)
	if !VerifySignature(nodePub, transcript, sig) {
		return nil, errors.New("invalid node Ed25519 signature on E2E handshake")
	}
	peerPub, err := ecdh.X25519().NewPublicKey(serverEcdhPub)
	if err != nil {
		return nil, fmt.Errorf("parse server X25519 key: %w", err)
	}
	shared, err := ci.priv.ECDH(peerPub)
	if err != nil {
		return nil, fmt.Errorf("client ECDH failed: %w", err)
	}
	defer clear(shared)
	return newSessionFromSharedSecret(
		false, shared, nodePub, ci.ClientEcdhPub, ci.ClientRandom, serverEcdhPub, serverRandom,
		ci.RoomCode, ci.ClientMinVer, ci.ClientMaxVer, selectedVer,
	)
}

// Seal шифрует полезную нагрузку с согласованным внешним заголовком MsgEncrypted.
func (s *Session) Seal(plaintext []byte) (uint64, []byte, error) {
	ver := uint16(s.outerProtoVer.Load())
	if ver == 0 {
		ver = defaultOuterProtoVersion
	}
	return s.SealWithHeader(ver, defaultOuterEncryptedMsg, 0, 0, plaintext)
}

// SealWithHeader шифрует полезную нагрузку, связывая в AAD внешний 8-байтный заголовок, направление и seq.
func (s *Session) SealWithHeader(version uint16, msgType, flags uint8, reqID uint32, plaintext []byte) (uint64, []byte, error) {
	s.sendMu.Lock()
	defer s.sendMu.Unlock()

	if s.sendSeq == 0 || s.sendSeq == math.MaxUint64 {
		return 0, nil, errors.New("E2E send sequence exhausted")
	}
	seq := s.sendSeq
	s.sendSeq++

	var nonce [GCMNonceSize]byte
	copy(nonce[0:4], s.sendIV[:])
	binary.BigEndian.PutUint64(nonce[4:12], seq)

	aad := buildEncryptedAAD(version, msgType, flags, reqID, s.sendDir, seq)
	ct := s.sendAEAD.Seal(nil, nonce[:], plaintext, aad[:])
	return seq, ct, nil
}

// Open проверяет строгую монотонность seq и расшифровывает сообщение с согласованным внешним заголовком.
func (s *Session) Open(seq uint64, ciphertext []byte) ([]byte, error) {
	ver := uint16(s.outerProtoVer.Load())
	if ver == 0 {
		ver = defaultOuterProtoVersion
	}
	return s.OpenWithHeader(ver, defaultOuterEncryptedMsg, 0, 0, seq, ciphertext)
}

// OpenWithHeader расшифровывает сообщение, сверяя полный внешний заголовок, направление и строгий seq.
func (s *Session) OpenWithHeader(version uint16, msgType, flags uint8, reqID uint32, seq uint64, ciphertext []byte) ([]byte, error) {
	s.recvMu.Lock()
	defer s.recvMu.Unlock()

	if seq != s.recvSeq {
		return nil, fmt.Errorf("unexpected E2E sequence: got %d, expected %d", seq, s.recvSeq)
	}
	if len(ciphertext) < GCMTagSize {
		return nil, errors.New("truncated E2E ciphertext")
	}

	var nonce [GCMNonceSize]byte
	copy(nonce[0:4], s.recvIV[:])
	binary.BigEndian.PutUint64(nonce[4:12], seq)

	aad := buildEncryptedAAD(version, msgType, flags, reqID, s.recvDir, seq)
	pt, err := s.recvAEAD.Open(nil, nonce[:], ciphertext, aad[:])
	if err != nil {
		return nil, fmt.Errorf("E2E decrypt failed: %w", err)
	}
	s.recvSeq++
	return pt, nil
}

func buildEncryptedAAD(version uint16, msgType, flags uint8, reqID uint32, dir byte, seq uint64) [17]byte {
	var aad [17]byte
	binary.BigEndian.PutUint16(aad[0:2], version)
	aad[2] = msgType
	aad[3] = flags
	binary.BigEndian.PutUint32(aad[4:8], reqID)
	aad[8] = dir
	binary.BigEndian.PutUint64(aad[9:17], seq)
	return aad
}

func isAllZero(b []byte) bool {
	var acc byte
	for _, v := range b {
		acc |= v
	}
	return acc == 0
}
