package protocol

import (
	"errors"
	"fmt"
)

// Admin action codes shared by MsgWhitelist and MsgMirror.
const (
	AdminActionAdd    uint8 = 0
	AdminActionRemove uint8 = 1
	AdminActionList   uint8 = 2
)

const (
	maxAdminTargetLen  = 64
	maxServerNameLen   = 128
	maxMirrorAddrLen   = 256
	maxMirrorInputCnt  = 64
	maxWhitelistAckCnt = 10000
	maxMirrorAckSrvCnt = 1024
)

// WhitelistMsg encodes MsgWhitelist (client -> server).
type WhitelistMsg struct {
	Action     uint8
	TargetName string
}

// WhitelistEntryWire encodes a single player record inside MsgWhitelistAck.
type WhitelistEntryWire struct {
	UUID [16]byte
	Name string
}

// WhitelistAckMsg encodes MsgWhitelistAck (server -> client).
type WhitelistAckMsg struct {
	Action        uint8
	Changed       bool
	TargetUUID    [16]byte
	TargetName    string
	KickedClients uint32
	Entries       []WhitelistEntryWire
}

// MirrorMsg encodes MsgMirror (client -> server).
type MirrorMsg struct {
	Action     uint8
	RemoveAll  bool
	ServerName string
	Addresses  []string
}

// MirrorServerWire encodes a logical server and its normalized mirror addresses inside MsgMirrorAck.
type MirrorServerWire struct {
	Name      string
	Addresses []string
}

// MirrorAckMsg encodes MsgMirrorAck (server -> client).
type MirrorAckMsg struct {
	Action          uint8
	Changed         bool
	RemoveAll       bool
	TargetServer    string
	Addresses       []string
	AffectedClients uint32
	Servers         []MirrorServerWire
}

func boolToU8(v bool) uint8 {
	if v {
		return 1
	}
	return 0
}

func isValidAdminAction(action uint8) bool {
	return action <= AdminActionList
}

func readUUID16(rd *reader) ([16]byte, error) {
	var out [16]byte
	raw, err := rd.readBytesN(16)
	if err != nil {
		return out, err
	}
	copy(out[:], raw)
	return out, nil
}

func writeStringSlice(wr *writer, items []string) {
	if len(items) > maxMirrorInputCnt {
		items = items[:maxMirrorInputCnt]
	}
	wr.writeU16(uint16(len(items)))
	for _, item := range items {
		wr.writeString(item)
	}
}

func readStringSlice(rd *reader, maxCount, maxElemLen int, label string) ([]string, error) {
	cntU16, err := rd.readU16()
	if err != nil {
		return nil, err
	}
	cnt := int(cntU16)
	if cnt > maxCount {
		return nil, fmt.Errorf("%s count exceeds limit (%d > %d)", label, cnt, maxCount)
	}
	if cnt > rd.remaining()/2 {
		return nil, ErrTruncated
	}
	out := make([]string, 0, cnt)
	for i := 0; i < cnt; i++ {
		s, err := rd.readString(maxElemLen)
		if err != nil {
			return nil, err
		}
		out = append(out, s)
	}
	return out, nil
}

// EncodeWhitelist encodes MsgWhitelist.
func EncodeWhitelist(reqID uint32, msg WhitelistMsg) []byte {
	var wr writer
	wr.writeU8(msg.Action)
	wr.writeString(msg.TargetName)
	return EncodeFrame(MsgWhitelist, reqID, wr.buf.Bytes())
}

// DecodeWhitelist decodes MsgWhitelist.
func DecodeWhitelist(payload []byte) (WhitelistMsg, error) {
	rd := newReader(payload)
	action, err := rd.readU8()
	if err != nil {
		return WhitelistMsg{}, err
	}
	if !isValidAdminAction(action) {
		return WhitelistMsg{}, fmt.Errorf("invalid whitelist action: %d", action)
	}
	target, err := rd.readString(maxAdminTargetLen)
	if err != nil {
		return WhitelistMsg{}, err
	}
	if rd.remaining() != 0 {
		return WhitelistMsg{}, errors.New("trailing bytes in Whitelist")
	}
	return WhitelistMsg{
		Action:     action,
		TargetName: target,
	}, nil
}

// EncodeWhitelistAck encodes MsgWhitelistAck.
func EncodeWhitelistAck(reqID uint32, msg WhitelistAckMsg) []byte {
	var wr writer
	wr.writeU8(msg.Action)
	wr.writeU8(boolToU8(msg.Changed))
	wr.buf.Write(msg.TargetUUID[:])
	wr.writeString(msg.TargetName)
	wr.writeU32(msg.KickedClients)
	count := len(msg.Entries)
	if count > maxWhitelistAckCnt {
		count = maxWhitelistAckCnt
	}
	wr.writeU16(uint16(count))
	for i := 0; i < count; i++ {
		e := msg.Entries[i]
		wr.buf.Write(e.UUID[:])
		wr.writeString(e.Name)
	}
	return EncodeFrame(MsgWhitelistAck, reqID, wr.buf.Bytes())
}

// DecodeWhitelistAck decodes MsgWhitelistAck.
func DecodeWhitelistAck(payload []byte) (WhitelistAckMsg, error) {
	rd := newReader(payload)
	action, err := rd.readU8()
	if err != nil {
		return WhitelistAckMsg{}, err
	}
	if !isValidAdminAction(action) {
		return WhitelistAckMsg{}, fmt.Errorf("invalid whitelist ack action: %d", action)
	}
	changedByte, err := rd.readU8()
	if err != nil {
		return WhitelistAckMsg{}, err
	}
	targetUUID, err := readUUID16(rd)
	if err != nil {
		return WhitelistAckMsg{}, err
	}
	targetName, err := rd.readString(maxAdminTargetLen)
	if err != nil {
		return WhitelistAckMsg{}, err
	}
	kicked, err := rd.readU32()
	if err != nil {
		return WhitelistAckMsg{}, err
	}
	cntU16, err := rd.readU16()
	if err != nil {
		return WhitelistAckMsg{}, err
	}
	cnt := int(cntU16)
	if cnt > maxWhitelistAckCnt {
		return WhitelistAckMsg{}, fmt.Errorf("whitelist entry count exceeds limit (%d > %d)", cnt, maxWhitelistAckCnt)
	}
	if cnt > rd.remaining()/18 {
		return WhitelistAckMsg{}, ErrTruncated
	}
	entries := make([]WhitelistEntryWire, 0, cnt)
	for i := 0; i < cnt; i++ {
		u, err := readUUID16(rd)
		if err != nil {
			return WhitelistAckMsg{}, err
		}
		name, err := rd.readString(maxAdminTargetLen)
		if err != nil {
			return WhitelistAckMsg{}, err
		}
		entries = append(entries, WhitelistEntryWire{UUID: u, Name: name})
	}
	if rd.remaining() != 0 {
		return WhitelistAckMsg{}, errors.New("trailing bytes in WhitelistAck")
	}
	return WhitelistAckMsg{
		Action:        action,
		Changed:       changedByte != 0,
		TargetUUID:    targetUUID,
		TargetName:    targetName,
		KickedClients: kicked,
		Entries:       entries,
	}, nil
}

// EncodeMirror encodes MsgMirror.
func EncodeMirror(reqID uint32, msg MirrorMsg) []byte {
	var wr writer
	wr.writeU8(msg.Action)
	wr.writeU8(boolToU8(msg.RemoveAll))
	wr.writeString(msg.ServerName)
	writeStringSlice(&wr, msg.Addresses)
	return EncodeFrame(MsgMirror, reqID, wr.buf.Bytes())
}

// DecodeMirror decodes MsgMirror.
func DecodeMirror(payload []byte) (MirrorMsg, error) {
	rd := newReader(payload)
	action, err := rd.readU8()
	if err != nil {
		return MirrorMsg{}, err
	}
	if !isValidAdminAction(action) {
		return MirrorMsg{}, fmt.Errorf("invalid mirror action: %d", action)
	}
	removeAllByte, err := rd.readU8()
	if err != nil {
		return MirrorMsg{}, err
	}
	serverName, err := rd.readString(maxServerNameLen)
	if err != nil {
		return MirrorMsg{}, err
	}
	addrs, err := readStringSlice(rd, maxMirrorInputCnt, maxMirrorAddrLen, "mirror address")
	if err != nil {
		return MirrorMsg{}, err
	}
	if rd.remaining() != 0 {
		return MirrorMsg{}, errors.New("trailing bytes in Mirror")
	}
	return MirrorMsg{
		Action:     action,
		RemoveAll:  removeAllByte != 0,
		ServerName: serverName,
		Addresses:  addrs,
	}, nil
}

// EncodeMirrorAck encodes MsgMirrorAck.
func EncodeMirrorAck(reqID uint32, msg MirrorAckMsg) []byte {
	var wr writer
	wr.writeU8(msg.Action)
	wr.writeU8(boolToU8(msg.Changed))
	wr.writeU8(boolToU8(msg.RemoveAll))
	wr.writeString(msg.TargetServer)
	writeStringSlice(&wr, msg.Addresses)
	wr.writeU32(msg.AffectedClients)
	srvCount := len(msg.Servers)
	if srvCount > maxMirrorAckSrvCnt {
		srvCount = maxMirrorAckSrvCnt
	}
	wr.writeU16(uint16(srvCount))
	for i := 0; i < srvCount; i++ {
		srv := msg.Servers[i]
		wr.writeString(srv.Name)
		writeStringSlice(&wr, srv.Addresses)
	}
	return EncodeFrame(MsgMirrorAck, reqID, wr.buf.Bytes())
}

// DecodeMirrorAck decodes MsgMirrorAck.
func DecodeMirrorAck(payload []byte) (MirrorAckMsg, error) {
	rd := newReader(payload)
	action, err := rd.readU8()
	if err != nil {
		return MirrorAckMsg{}, err
	}
	if !isValidAdminAction(action) {
		return MirrorAckMsg{}, fmt.Errorf("invalid mirror ack action: %d", action)
	}
	changedByte, err := rd.readU8()
	if err != nil {
		return MirrorAckMsg{}, err
	}
	removeAllByte, err := rd.readU8()
	if err != nil {
		return MirrorAckMsg{}, err
	}
	targetServer, err := rd.readString(maxServerNameLen)
	if err != nil {
		return MirrorAckMsg{}, err
	}
	addrs, err := readStringSlice(rd, maxMirrorInputCnt, maxMirrorAddrLen, "mirror address")
	if err != nil {
		return MirrorAckMsg{}, err
	}
	affected, err := rd.readU32()
	if err != nil {
		return MirrorAckMsg{}, err
	}
	srvCntU16, err := rd.readU16()
	if err != nil {
		return MirrorAckMsg{}, err
	}
	srvCnt := int(srvCntU16)
	if srvCnt > maxMirrorAckSrvCnt {
		return MirrorAckMsg{}, fmt.Errorf("mirror server count exceeds limit (%d > %d)", srvCnt, maxMirrorAckSrvCnt)
	}
	if srvCnt > rd.remaining()/4 {
		return MirrorAckMsg{}, ErrTruncated
	}
	servers := make([]MirrorServerWire, 0, srvCnt)
	for i := 0; i < srvCnt; i++ {
		srvName, err := rd.readString(maxServerNameLen)
		if err != nil {
			return MirrorAckMsg{}, err
		}
		srvAddrs, err := readStringSlice(rd, maxMirrorInputCnt, maxMirrorAddrLen, "mirror server address")
		if err != nil {
			return MirrorAckMsg{}, err
		}
		servers = append(servers, MirrorServerWire{
			Name:      srvName,
			Addresses: srvAddrs,
		})
	}
	if rd.remaining() != 0 {
		return MirrorAckMsg{}, errors.New("trailing bytes in MirrorAck")
	}
	return MirrorAckMsg{
		Action:          action,
		Changed:         changedByte != 0,
		RemoveAll:       removeAllByte != 0,
		TargetServer:    targetServer,
		Addresses:       addrs,
		AffectedClients: affected,
		Servers:         servers,
	}, nil
}
