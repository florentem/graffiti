package e2e

import (
	"crypto/ed25519"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math/big"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
)

const (
	// CodeAlphabet исключает визуально похожие символы (0, O, 1, I, L).
	CodeAlphabet = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"
	// RoomCodeLength задаёт фиксированную длину коротких кодов комнат.
	RoomCodeLength = 6
	// NodeIDHexLen — длина шестнадцатеричного идентификатора узла (12 байт = 96 бит).
	NodeIDHexLen = 24
)

type keyFile struct {
	Version    int    `json:"version"`
	SeedBase64 string `json:"seed_base64"`
}

// Identity хранит постоянную пару ключей Ed25519 узла и производный node_id.
type Identity struct {
	PrivKey ed25519.PrivateKey
	PubKey  ed25519.PublicKey
	NodeID  string
}

// GenerateEphemeralIdentity создаёт временную пару Ed25519 в памяти (для тестов / fallback).
func GenerateEphemeralIdentity() (*Identity, error) {
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("generate Ed25519 key: %w", err)
	}
	return &Identity{
		PrivKey: priv,
		PubKey:  pub,
		NodeID:  DeriveNodeID(pub),
	}, nil
}

// LoadOrCreateIdentity загружает node.key с диска или генерирует новый файл ключа с правами 0600.
func LoadOrCreateIdentity(path string) (*Identity, error) {
	if strings.TrimSpace(path) == "" {
		return GenerateEphemeralIdentity()
	}

	raw, err := os.ReadFile(path)
	if err == nil {
		var kf keyFile
		if err := json.Unmarshal(raw, &kf); err != nil {
			return nil, fmt.Errorf("parse key file %s: %w", path, err)
		}
		seed, err := base64.StdEncoding.DecodeString(strings.TrimSpace(kf.SeedBase64))
		if err != nil || len(seed) != ed25519.SeedSize {
			return nil, fmt.Errorf("invalid Ed25519 seed in %s", path)
		}
		priv := ed25519.NewKeyFromSeed(seed)
		pub := priv.Public().(ed25519.PublicKey)
		return &Identity{
			PrivKey: priv,
			PubKey:  pub,
			NodeID:  DeriveNodeID(pub),
		}, nil
	}
	if !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("read key file %s: %w", path, err)
	}

	id, err := GenerateEphemeralIdentity()
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		return nil, fmt.Errorf("create key dir: %w", err)
	}

	kf := keyFile{
		Version:    1,
		SeedBase64: base64.StdEncoding.EncodeToString(id.PrivKey.Seed()),
	}
	encoded, err := json.MarshalIndent(kf, "", "  ")
	if err != nil {
		return nil, err
	}
	encoded = append(encoded, '\n')

	tmp, err := os.CreateTemp(filepath.Dir(path), ".tmp-key-*")
	if err != nil {
		return nil, err
	}
	tmpPath := tmp.Name()
	defer func() { _ = os.Remove(tmpPath) }()
	if _, err := tmp.Write(encoded); err != nil {
		_ = tmp.Close()
		return nil, err
	}
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		return nil, err
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return nil, err
	}
	if err := tmp.Close(); err != nil {
		return nil, err
	}
	if err := os.Rename(tmpPath, path); err != nil {
		return nil, err
	}
	return id, nil
}

// Sign подписывает сообщение приватным ключом узла Ed25519.
func (id *Identity) Sign(msg []byte) []byte {
	return ed25519.Sign(id.PrivKey, msg)
}

// PubKeyBase64 возвращает публичный ключ в стандартном Base64.
func (id *Identity) PubKeyBase64() string {
	return base64.StdEncoding.EncodeToString(id.PubKey)
}

// VerifySignature проверяет подпись Ed25519 от известного публичного ключа (32 байта).
func VerifySignature(pubKey, msg, sig []byte) bool {
	if len(pubKey) != ed25519.PublicKeySize || len(sig) != ed25519.SignatureSize {
		return false
	}
	return ed25519.Verify(ed25519.PublicKey(pubKey), msg, sig)
}

// DeriveNodeID вычисляет детерминированный строковый ID узла из публичного ключа Ed25519.
func DeriveNodeID(pubKey []byte) string {
	sum := sha256.Sum256(pubKey)
	return hex.EncodeToString(sum[:NodeIDHexLen/2])
}

// NormalizeRoomCode приводит короткий код комнаты к каноническому виду и проверяет его алфавит.
func NormalizeRoomCode(raw string) (string, error) {
	trimmed := strings.ToUpper(strings.TrimSpace(raw))
	if len(trimmed) != RoomCodeLength {
		return "", fmt.Errorf("room code must be %d characters", RoomCodeLength)
	}
	for i := 0; i < len(trimmed); i++ {
		if !strings.ContainsRune(CodeAlphabet, rune(trimmed[i])) {
			return "", fmt.Errorf("room code contains invalid character %q", trimmed[i])
		}
	}
	return trimmed, nil
}

// GenerateRoomCode генерирует случайный 6-символьный код комнаты в алфавите без похожих символов.
func GenerateRoomCode() (string, error) {
	maxIdx := big.NewInt(int64(len(CodeAlphabet)))
	out := make([]byte, RoomCodeLength)
	for i := 0; i < RoomCodeLength; i++ {
		n, err := rand.Int(rand.Reader, maxIdx)
		if err != nil {
			return "", fmt.Errorf("generate room code: %w", err)
		}
		out[i] = CodeAlphabet[n.Int64()]
	}
	return string(out), nil
}

// HashClientIP возвращает необратимый для узла псевдоним IP игрока (HMAC-SHA256 с секретом релея).
// Для IPv6 берётся /64-подсеть, чтобы домашний роутер не обходил лимит сменой временного адреса.
func HashClientIP(hmacSecret []byte, nodeID, rawIP string) string {
	trimmed := strings.TrimSpace(rawIP)
	if trimmed == "" {
		trimmed = "unknown"
	}
	normalized := trimmed
	if addr, err := netip.ParseAddr(trimmed); err == nil {
		addr = addr.Unmap()
		if addr.Is6() {
			normalized = netip.PrefixFrom(addr, 64).Masked().Addr().String() + "/64"
		} else {
			normalized = addr.String()
		}
	}
	mac := hmac.New(sha256.New, hmacSecret)
	mac.Write([]byte(nodeID))
	mac.Write([]byte{':'})
	mac.Write([]byte(normalized))
	sum := mac.Sum(nil)
	return "iphash:" + hex.EncodeToString(sum[:8])
}
