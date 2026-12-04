package protocol

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"

	"graffiti-server/internal/storage"
)

var ErrTruncated = errors.New("unexpected end of binary message")

// DecodeFrame разбирает заголовок фрейма (8 байт) и возвращает полезную нагрузку.
func DecodeFrame(data []byte) (Frame, error) {
	if len(data) < HeaderSize {
		return Frame{}, fmt.Errorf("%w: length %d < %d", ErrTruncated, len(data), HeaderSize)
	}
	return Frame{
		Version:   binary.BigEndian.Uint16(data[0:2]),
		Type:      data[2],
		Flags:     data[3],
		RequestID: binary.BigEndian.Uint32(data[4:8]),
		Payload:   data[8:],
	}, nil
}

// EncodeFrame кодирует фрейм с заголовком и телом сообщения.
func EncodeFrame(msgType uint8, reqID uint32, payload []byte) []byte {
	buf := make([]byte, HeaderSize+len(payload))
	binary.BigEndian.PutUint16(buf[0:2], ProtocolVersion)
	buf[2] = msgType
	buf[3] = 0
	binary.BigEndian.PutUint32(buf[4:8], reqID)
	copy(buf[HeaderSize:], payload)
	return buf
}

type reader struct {
	r *bytes.Reader
}

func newReader(b []byte) *reader {
	return &reader{r: bytes.NewReader(b)}
}

func (rd *reader) remaining() int {
	return rd.r.Len()
}

func (rd *reader) readU8() (uint8, error) {
	b, err := rd.r.ReadByte()
	if err != nil {
		return 0, ErrTruncated
	}
	return b, nil
}

func (rd *reader) readU16() (uint16, error) {
	var v uint16
	if err := binary.Read(rd.r, binary.BigEndian, &v); err != nil {
		return 0, ErrTruncated
	}
	return v, nil
}

func (rd *reader) readU32() (uint32, error) {
	var v uint32
	if err := binary.Read(rd.r, binary.BigEndian, &v); err != nil {
		return 0, ErrTruncated
	}
	return v, nil
}

func (rd *reader) readI32() (int32, error) {
	var v int32
	if err := binary.Read(rd.r, binary.BigEndian, &v); err != nil {
		return 0, ErrTruncated
	}
	return v, nil
}

func (rd *reader) readI64() (int64, error) {
	var v int64
	if err := binary.Read(rd.r, binary.BigEndian, &v); err != nil {
		return 0, ErrTruncated
	}
	return v, nil
}

func (rd *reader) readU64() (uint64, error) {
	var v uint64
	if err := binary.Read(rd.r, binary.BigEndian, &v); err != nil {
		return 0, ErrTruncated
	}
	return v, nil
}

func (rd *reader) readBytesN(n int) ([]byte, error) {
	if n < 0 || n > rd.r.Len() {
		return nil, ErrTruncated
	}
	b := make([]byte, n)
	if _, err := io.ReadFull(rd.r, b); err != nil {
		return nil, ErrTruncated
	}
	return b, nil
}

func (rd *reader) readString(maxLen int) (string, error) {
	l, err := rd.readU16()
	if err != nil {
		return "", err
	}
	if int(l) > maxLen {
		return "", fmt.Errorf("string exceeds max %d bytes", maxLen)
	}
	b, err := rd.readBytesN(int(l))
	if err != nil {
		return "", err
	}
	return string(b), nil
}

type writer struct {
	buf bytes.Buffer
}

func (wr *writer) writeU8(v uint8)   { wr.buf.WriteByte(v) }
func (wr *writer) writeU16(v uint16) { _ = binary.Write(&wr.buf, binary.BigEndian, v) }
func (wr *writer) writeU32(v uint32) { _ = binary.Write(&wr.buf, binary.BigEndian, v) }
func (wr *writer) writeU64(v uint64) { _ = binary.Write(&wr.buf, binary.BigEndian, v) }
func (wr *writer) writeI32(v int32)  { _ = binary.Write(&wr.buf, binary.BigEndian, v) }
func (wr *writer) writeI64(v int64)  { _ = binary.Write(&wr.buf, binary.BigEndian, v) }

func (wr *writer) writeString(s string) {
	if len(s) > math.MaxUint16 {
		s = s[:math.MaxUint16]
	}
	wr.writeU16(uint16(len(s)))
	wr.buf.WriteString(s)
}

func (wr *writer) writeBytes32(b []byte) {
	wr.writeU32(uint32(len(b)))
	wr.buf.Write(b)
}

// DecodeE2EInit декодирует MsgE2EInit.
func DecodeE2EInit(payload []byte) (E2EInitMsg, error) {
	rd := newReader(payload)
	ecdhB, err := rd.readBytesN(32)
	if err != nil {
		return E2EInitMsg{}, err
	}
	rndB, err := rd.readBytesN(16)
	if err != nil {
		return E2EInitMsg{}, err
	}
	code, err := rd.readString(32)
	if err != nil {
		return E2EInitMsg{}, err
	}
	if rd.remaining() != 0 {
		return E2EInitMsg{}, errors.New("trailing bytes in E2EInit")
	}
	var msg E2EInitMsg
	copy(msg.ClientEcdhPub[:], ecdhB)
	copy(msg.ClientRandom[:], rndB)
	msg.RoomCode = code
	return msg, nil
}

// EncodeE2EResponse кодирует MsgE2EResponse.
func EncodeE2EResponse(reqID uint32, msg E2EResponseMsg) []byte {
	var wr writer
	wr.buf.Write(msg.NodePubKey[:])
	wr.buf.Write(msg.ServerEcdhPub[:])
	wr.buf.Write(msg.ServerRandom[:])
	wr.buf.Write(msg.Signature[:])
	return EncodeFrame(MsgE2EResponse, reqID, wr.buf.Bytes())
}

// EncodeEncrypted кодирует MsgEncrypted (8-байтный seq + шифротекст).
func EncodeEncrypted(reqID uint32, seq uint64, ciphertext []byte) []byte {
	var wr writer
	wr.writeU64(seq)
	wr.buf.Write(ciphertext)
	return EncodeFrame(MsgEncrypted, reqID, wr.buf.Bytes())
}

// DecodeEncrypted декодирует MsgEncrypted.
func DecodeEncrypted(payload []byte) (EncryptedMsg, error) {
	rd := newReader(payload)
	seq, err := rd.readU64()
	if err != nil {
		return EncryptedMsg{}, err
	}
	ct, err := rd.readBytesN(rd.remaining())
	if err != nil {
		return EncryptedMsg{}, err
	}
	return EncryptedMsg{Seq: seq, Ciphertext: ct}, nil
}

// DecodeHello декодирует MsgHello.
func DecodeHello(payload []byte) (HelloMsg, error) {
	rd := newReader(payload)
	ver, err := rd.readString(128)
	if err != nil {
		return HelloMsg{}, err
	}
	if rd.remaining() != 0 {
		return HelloMsg{}, errors.New("trailing bytes in Hello")
	}
	return HelloMsg{ClientModVersion: ver}, nil
}

// EncodeAuthChallenge кодирует MsgAuthChallenge.
func EncodeAuthChallenge(reqID uint32, msg AuthChallengeMsg) []byte {
	var wr writer
	wr.writeString(msg.ServerID)
	wr.writeI64(msg.ChallengeExpiresAt)
	wr.writeString(msg.NodeName)
	return EncodeFrame(MsgAuthChallenge, reqID, wr.buf.Bytes())
}

// DecodeAuth декодирует MsgAuth.
func DecodeAuth(payload []byte) (AuthMsg, error) {
	rd := newReader(payload)
	mode, err := rd.readU8()
	if err != nil {
		return AuthMsg{}, err
	}
	var msg AuthMsg
	msg.Mode = mode
	switch mode {
	case AuthModeMojang:
		name, err := rd.readString(64)
		if err != nil {
			return AuthMsg{}, err
		}
		msg.Username = name
	case AuthModeToken:
		uuidB, err := rd.readBytesN(16)
		if err != nil {
			return AuthMsg{}, err
		}
		copy(msg.UUID[:], uuidB)
		tok, err := rd.readString(256)
		if err != nil {
			return AuthMsg{}, err
		}
		msg.SessionToken = tok
	default:
		return AuthMsg{}, fmt.Errorf("unknown Auth mode: %d", mode)
	}
	if rd.remaining() != 0 {
		return AuthMsg{}, errors.New("trailing bytes in Auth")
	}
	return msg, nil
}

// EncodeAuthAck кодирует MsgAuthAck.
func EncodeAuthAck(reqID uint32, msg AuthAckMsg) []byte {
	var wr writer
	wr.buf.Write(msg.UUID[:])
	wr.writeString(msg.Username)
	wr.writeString(msg.SessionToken)
	wr.writeI64(msg.ExpiresAt)
	wr.writeI64(msg.MaxValidUntil)
	if msg.IsAdmin {
		wr.writeU8(1)
	} else {
		wr.writeU8(0)
	}
	return EncodeFrame(MsgAuthAck, reqID, wr.buf.Bytes())
}

// EncodeRoleUpdate кодирует MsgRoleUpdate.
func EncodeRoleUpdate(msg RoleUpdateMsg) []byte {
	var wr writer
	if msg.IsAdmin {
		wr.writeU8(1)
	} else {
		wr.writeU8(0)
	}
	return EncodeFrame(MsgRoleUpdate, 0, wr.buf.Bytes())
}

// DecodeWorldContext декодирует MsgWorldContext.
func DecodeWorldContext(payload []byte, maxFingerprints int) (WorldContextMsg, error) {
	rd := newReader(payload)
	rawAddr, err := rd.readString(512)
	if err != nil {
		return WorldContextMsg{}, err
	}
	dimID, err := rd.readString(256)
	if err != nil {
		return WorldContextMsg{}, err
	}
	dimTypeID, err := rd.readString(256)
	if err != nil {
		return WorldContextMsg{}, err
	}
	seed, err := rd.readI64()
	if err != nil {
		return WorldContextMsg{}, err
	}
	extID, err := rd.readString(256)
	if err != nil {
		return WorldContextMsg{}, err
	}
	viaLoginByte, err := rd.readU8()
	if err != nil {
		return WorldContextMsg{}, err
	}
	fps, err := readFingerprints(rd, maxFingerprints)
	if err != nil {
		return WorldContextMsg{}, err
	}
	if rd.remaining() != 0 {
		return WorldContextMsg{}, errors.New("trailing bytes in WorldContext")
	}
	return WorldContextMsg{
		RawAddress:      rawAddr,
		DimensionID:     dimID,
		DimensionTypeID: dimTypeID,
		BiomeZoomSeed:   seed,
		ExternalWorldID: extID,
		ViaLogin:        viaLoginByte != 0,
		Fingerprints:    fps,
	}, nil
}

// DecodeChunkFingerprints декодирует MsgChunkFingerprints.
func DecodeChunkFingerprints(payload []byte, maxFingerprints int) (ChunkFingerprintsMsg, error) {
	rd := newReader(payload)
	dimID, err := rd.readString(256)
	if err != nil {
		return ChunkFingerprintsMsg{}, err
	}
	fps, err := readFingerprints(rd, maxFingerprints)
	if err != nil {
		return ChunkFingerprintsMsg{}, err
	}
	if rd.remaining() != 0 {
		return ChunkFingerprintsMsg{}, errors.New("trailing bytes in ChunkFingerprints")
	}
	return ChunkFingerprintsMsg{
		DimensionID:  dimID,
		Fingerprints: fps,
	}, nil
}

func readFingerprints(rd *reader, maxFingerprints int) ([]storage.ChunkFingerprint, error) {
	cnt, err := rd.readU16()
	if err != nil {
		return nil, err
	}
	if int(cnt) > maxFingerprints {
		return nil, fmt.Errorf("fingerprint count %d exceeds limit %d", cnt, maxFingerprints)
	}
	fps := make([]storage.ChunkFingerprint, cnt)
	for i := 0; i < int(cnt); i++ {
		cx, err := rd.readI32()
		if err != nil {
			return nil, err
		}
		cz, err := rd.readI32()
		if err != nil {
			return nil, err
		}
		h, err := rd.readI64()
		if err != nil {
			return nil, err
		}
		fps[i] = storage.ChunkFingerprint{ChunkX: cx, ChunkZ: cz, Hash: h}
	}
	return fps, nil
}

// EncodeContextAck кодирует MsgContextAck.
func EncodeContextAck(reqID uint32, msg ContextAckMsg) []byte {
	var wr writer
	wr.writeI64(msg.ServerID)
	wr.writeString(msg.ServerName)
	wr.writeI64(msg.BackendID)
	wr.writeString(msg.BackendName)
	wr.writeString(msg.DimensionID)
	wr.writeString(msg.ResolutionMethod)
	return EncodeFrame(MsgContextAck, reqID, wr.buf.Bytes())
}

// DecodeSubscribe декодирует MsgSubscribe.
func DecodeSubscribe(payload []byte) (SubscribeMsg, error) {
	rd := newReader(payload)
	minX, err := rd.readI32()
	if err != nil {
		return SubscribeMsg{}, err
	}
	maxX, err := rd.readI32()
	if err != nil {
		return SubscribeMsg{}, err
	}
	minZ, err := rd.readI32()
	if err != nil {
		return SubscribeMsg{}, err
	}
	maxZ, err := rd.readI32()
	if err != nil {
		return SubscribeMsg{}, err
	}
	if rd.remaining() != 0 {
		return SubscribeMsg{}, errors.New("trailing bytes in Subscribe")
	}
	return SubscribeMsg{
		MinChunkX: minX,
		MaxChunkX: maxX,
		MinChunkZ: minZ,
		MaxChunkZ: maxZ,
	}, nil
}

// readLayers читает список слоёв в формате MsgCreate (общий для Create и Edit).
func readLayers(rd *reader, maxLayers int) ([]storage.LayerInput, error) {
	cnt, err := rd.readU16()
	if err != nil {
		return nil, err
	}
	if cnt == 0 || int(cnt) > maxLayers {
		return nil, fmt.Errorf("invalid layer count %d (max %d)", cnt, maxLayers)
	}
	layers := make([]storage.LayerInput, cnt)
	for i := 0; i < int(cnt); i++ {
		bx, err := rd.readI32()
		if err != nil {
			return nil, err
		}
		by, err := rd.readI32()
		if err != nil {
			return nil, err
		}
		bz, err := rd.readI32()
		if err != nil {
			return nil, err
		}
		surfaceID, err := rd.readU16()
		if err != nil {
			return nil, err
		}
		face, err := rd.readU8()
		if err != nil {
			return nil, err
		}
		qvBytes, err := rd.readBytesN(storage.QuadVertsSize)
		if err != nil {
			return nil, err
		}
		var qv [storage.QuadVertsSize]byte
		copy(qv[:], qvBytes)
		tfmt, err := rd.readU8()
		if err != nil {
			return nil, err
		}
		w, err := rd.readU16()
		if err != nil {
			return nil, err
		}
		h, err := rd.readU16()
		if err != nil {
			return nil, err
		}
		bHash, err := rd.readI64()
		if err != nil {
			return nil, err
		}
		tLen, err := rd.readU32()
		if err != nil {
			return nil, err
		}
		if tLen == 0 || int(tLen) > rd.remaining() {
			return nil, fmt.Errorf("invalid texels length %d", tLen)
		}
		texels, err := rd.readBytesN(int(tLen))
		if err != nil {
			return nil, err
		}
		layers[i] = storage.LayerInput{
			BlockX:      bx,
			BlockY:      by,
			BlockZ:      bz,
			SurfaceID:   surfaceID,
			Face:        face,
			QuadVerts:   qv,
			TexelFormat: tfmt,
			Width:       w,
			Height:      h,
			BlockHash:   bHash,
			Texels:      texels,
		}
	}
	return layers, nil
}

// DecodeCreate декодирует MsgCreate.
func DecodeCreate(payload []byte, maxLayers int) (CreateMsg, error) {
	rd := newReader(payload)
	layers, err := readLayers(rd, maxLayers)
	if err != nil {
		return CreateMsg{}, err
	}
	if rd.remaining() != 0 {
		return CreateMsg{}, errors.New("trailing bytes in Create")
	}
	return CreateMsg{Layers: layers}, nil
}

// DecodeEdit декодирует MsgEdit: id рисунка и полный новый набор его слоёв (формат как в Create).
func DecodeEdit(payload []byte, maxLayers int) (EditMsg, error) {
	rd := newReader(payload)
	drawingID, err := rd.readI64()
	if err != nil {
		return EditMsg{}, err
	}
	layers, err := readLayers(rd, maxLayers)
	if err != nil {
		return EditMsg{}, err
	}
	if rd.remaining() != 0 {
		return EditMsg{}, errors.New("trailing bytes in Edit")
	}
	return EditMsg{DrawingID: drawingID, Layers: layers}, nil
}

// EncodeEditAck кодирует MsgEditAck.
func EncodeEditAck(reqID uint32, msg EditAckMsg) []byte {
	var wr writer
	wr.writeI64(msg.DrawingID)
	wr.writeI64(msg.Seq)
	return EncodeFrame(MsgEditAck, reqID, wr.buf.Bytes())
}

// DecodeRestore декодирует MsgRestore: действие и id рисунка (для List/Last — 0).
func DecodeRestore(payload []byte) (RestoreMsg, error) {
	rd := newReader(payload)
	action, err := rd.readU8()
	if err != nil {
		return RestoreMsg{}, err
	}
	drawingID, err := rd.readI64()
	if err != nil {
		return RestoreMsg{}, err
	}
	if rd.remaining() != 0 {
		return RestoreMsg{}, errors.New("trailing bytes in Restore")
	}
	if action > RestoreActionLast {
		return RestoreMsg{}, fmt.Errorf("unsupported restore action: %d", action)
	}
	return RestoreMsg{Action: action, DrawingID: drawingID}, nil
}

// EncodeRestoreAck кодирует MsgRestoreAck.
func EncodeRestoreAck(reqID uint32, msg RestoreAckMsg) []byte {
	var wr writer
	wr.writeU8(msg.Action)
	if msg.Action == RestoreActionList {
		wr.writeU16(uint16(len(msg.Entries)))
		for _, e := range msg.Entries {
			wr.writeI64(e.DrawingID)
			wr.writeI64(e.Seq)
			wr.writeString(e.AuthorName)
			wr.writeString(e.DeletedByName)
			wr.writeI64(e.DeletedAt)
			wr.writeU16(e.Layers)
			wr.writeI32(e.CenterX)
			wr.writeI32(e.CenterY)
			wr.writeI32(e.CenterZ)
			wr.writeI32(e.SizeX)
			wr.writeI32(e.SizeY)
			wr.writeI32(e.SizeZ)
		}
	} else {
		wr.writeI64(msg.DrawingID)
		wr.writeI64(msg.Seq)
		wr.writeU16(msg.Layers)
	}
	return EncodeFrame(MsgRestoreAck, reqID, wr.buf.Bytes())
}

// EncodeCreateAck кодирует MsgCreateAck.
func EncodeCreateAck(reqID uint32, msg CreateAckMsg) []byte {
	var wr writer
	wr.writeI64(msg.DrawingID)
	wr.writeI64(msg.Seq)
	wr.writeI64(msg.CreatedAt)
	return EncodeFrame(MsgCreateAck, reqID, wr.buf.Bytes())
}

// EncodeSnapshot кодирует один батч MsgSnapshot.
func EncodeSnapshot(reqID uint32, msg SnapshotMsg) []byte {
	var wr writer
	wr.writeU16(msg.BatchIndex)
	wr.writeU16(msg.BatchTotal)
	wr.writeU32(uint32(len(msg.Layers)))
	for _, l := range msg.Layers {
		writeWireLayer(&wr, l)
	}
	return EncodeFrame(MsgSnapshot, reqID, wr.buf.Bytes())
}

// EncodeUpdatePush кодирует MsgUpdatePush.
func EncodeUpdatePush(msg UpdatePushMsg) []byte {
	var wr writer
	wr.writeU32(uint32(len(msg.Layers)))
	for _, l := range msg.Layers {
		writeWireLayer(&wr, l)
	}
	return EncodeFrame(MsgUpdatePush, 0, wr.buf.Bytes())
}

// DecodeDelete декодирует MsgDelete.
func DecodeDelete(payload []byte) (DeleteMsg, error) {
	rd := newReader(payload)
	drawingID, err := rd.readI64()
	if err != nil {
		return DeleteMsg{}, err
	}
	if rd.remaining() != 0 {
		return DeleteMsg{}, errors.New("trailing bytes in Delete")
	}
	return DeleteMsg{DrawingID: drawingID}, nil
}

// EncodeDeleteAck кодирует MsgDeleteAck.
func EncodeDeleteAck(reqID uint32, msg DeleteAckMsg) []byte {
	return encodeDrawingIDFrame(MsgDeleteAck, reqID, msg.DrawingID)
}

// EncodeDeletePush кодирует MsgDeletePush.
func EncodeDeletePush(msg DeletePushMsg) []byte {
	return encodeDrawingIDFrame(MsgDeletePush, 0, msg.DrawingID)
}

func encodeDrawingIDFrame(msgType uint8, reqID uint32, drawingID int64) []byte {
	var wr writer
	wr.writeI64(drawingID)
	return EncodeFrame(msgType, reqID, wr.buf.Bytes())
}

func writeWireLayer(wr *writer, l WireLayer) {
	wr.writeI64(l.DrawingID)
	wr.writeI64(l.Seq)
	wr.buf.Write(l.AuthorUUID[:])
	wr.writeString(l.AuthorName)
	wr.writeI64(l.CreatedAt)
	wr.writeI32(l.BlockX)
	wr.writeI32(l.BlockY)
	wr.writeI32(l.BlockZ)
	wr.writeU16(l.SurfaceID)
	wr.writeU8(l.Face)
	wr.buf.Write(l.QuadVerts[:])
	wr.writeU8(l.TexelFormat)
	wr.writeU16(l.Width)
	wr.writeU16(l.Height)
	wr.writeI64(l.BlockHash)
	wr.writeBytes32(l.Texels)
}

// DecodePing декодирует MsgPing.
func DecodePing(payload []byte) (PingMsg, error) {
	rd := newReader(payload)
	ts, err := rd.readI64()
	if err != nil {
		return PingMsg{}, err
	}
	if rd.remaining() != 0 {
		return PingMsg{}, errors.New("trailing bytes in Ping")
	}
	return PingMsg{ClientTimeMs: ts}, nil
}

// EncodePong кодирует MsgPong.
func EncodePong(reqID uint32, msg PongMsg) []byte {
	var wr writer
	wr.writeI64(msg.ClientTimeMs)
	wr.writeI64(msg.ServerTimeMs)
	wr.writeI64(msg.SessionExpiresAt)
	return EncodeFrame(MsgPong, reqID, wr.buf.Bytes())
}

// EncodeError кодирует MsgError.
func EncodeError(reqID uint32, code uint16, message string) []byte {
	var wr writer
	wr.writeU16(code)
	wr.writeString(message)
	return EncodeFrame(MsgError, reqID, wr.buf.Bytes())
}
