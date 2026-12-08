package relay

import (
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"net/url"
	"strings"

	"graffiti-server/internal/config"
)

const (
	TunnelSubprotocol = "graffiti.tunnel.v1"
	TunnelHeaderSize  = 10
)

const (
	TunnelKindOpen   uint8 = 1 // Relay -> Node: [clientTokenLen u16][clientToken utf8]
	TunnelKindData   uint8 = 2 // Bidirectional: opaque binary frame (E2E)
	TunnelKindClose  uint8 = 3 // Bidirectional: [wsStatus u16][reason utf8]
	TunnelKindPing   uint8 = 4 // Bidirectional: [timestamp i64]
	TunnelKindPong   uint8 = 5 // Bidirectional: [timestamp i64]
	TunnelKindMeta   uint8 = 6 // Relay -> Node: [maxClients i32][nodeName utf8]
	TunnelKindCredit uint8 = 7 // Relay -> Node: [credits u32] поток обратного давления (flow control)
)

// TunnelFrame представляет один мультиплексированный пакет внутри WSS-туннеля Релей <-> Узел.
type TunnelFrame struct {
	StreamID uint64
	Kind     uint8
	Flags    uint8
	Payload  []byte
}

func EncodeTunnelFrame(streamID uint64, kind uint8, payload []byte) []byte {
	out := make([]byte, TunnelHeaderSize+len(payload))
	binary.BigEndian.PutUint64(out[0:8], streamID)
	out[8] = kind
	out[9] = 0
	copy(out[TunnelHeaderSize:], payload)
	return out
}

func DecodeTunnelFrame(data []byte) (TunnelFrame, error) {
	if len(data) < TunnelHeaderSize {
		return TunnelFrame{}, errors.New("truncated tunnel frame")
	}
	return TunnelFrame{
		StreamID: binary.BigEndian.Uint64(data[0:8]),
		Kind:     data[8],
		Flags:    data[9],
		Payload:  data[TunnelHeaderSize:],
	}, nil
}

func EncodeOpenStream(streamID uint64, clientAddr string) []byte {
	b := []byte(clientAddr)
	if len(b) > 512 {
		b = b[:512]
	}
	p := make([]byte, 2+len(b))
	binary.BigEndian.PutUint16(p[0:2], uint16(len(b)))
	copy(p[2:], b)
	return EncodeTunnelFrame(streamID, TunnelKindOpen, p)
}

func DecodeOpenStream(payload []byte) (string, error) {
	if len(payload) < 2 {
		return "", errors.New("truncated open stream payload")
	}
	n := int(binary.BigEndian.Uint16(payload[0:2]))
	if len(payload) != 2+n {
		return "", errors.New("invalid open stream payload length")
	}
	return string(payload[2:]), nil
}

func EncodeCloseStream(streamID uint64, wsCode uint16, reason string) []byte {
	b := []byte(reason)
	if len(b) > 256 {
		b = b[:256]
	}
	p := make([]byte, 2+len(b))
	binary.BigEndian.PutUint16(p[0:2], wsCode)
	copy(p[2:], b)
	return EncodeTunnelFrame(streamID, TunnelKindClose, p)
}

func DecodeCloseStream(payload []byte) (uint16, string, error) {
	if len(payload) < 2 {
		return 1000, "", errors.New("truncated close stream payload")
	}
	return binary.BigEndian.Uint16(payload[0:2]), string(payload[2:]), nil
}

func EncodeMetaUpdate(maxClients int, nodeName string) []byte {
	b := []byte(nodeName)
	if len(b) > 256 {
		b = b[:256]
	}
	p := make([]byte, 4+2+len(b))
	binary.BigEndian.PutUint32(p[0:4], uint32(int32(maxClients)))
	binary.BigEndian.PutUint16(p[4:6], uint16(len(b)))
	copy(p[6:], b)
	return EncodeTunnelFrame(0, TunnelKindMeta, p)
}

func DecodeMetaUpdate(payload []byte) (maxClients int, nodeName string, err error) {
	if len(payload) < 6 {
		return 0, "", errors.New("truncated meta update")
	}
	mc := int(int32(binary.BigEndian.Uint32(payload[0:4])))
	n := int(binary.BigEndian.Uint16(payload[4:6]))
	if len(payload) != 6+n {
		return 0, "", errors.New("invalid meta update length")
	}
	return mc, string(payload[6:]), nil
}

func EncodeStreamCredit(streamID uint64, credits uint32) []byte {
	var p [4]byte
	binary.BigEndian.PutUint32(p[:], credits)
	return EncodeTunnelFrame(streamID, TunnelKindCredit, p[:])
}

func DecodeStreamCredit(payload []byte) (uint32, error) {
	if len(payload) != 4 {
		return 0, errors.New("invalid stream credit payload length")
	}
	return binary.BigEndian.Uint32(payload), nil
}

// JSON HTTP-сообщения регистрации, статуса и рукопожатия туннеля.

type ChallengeResponse struct {
	Nonce       string `json:"nonce"`
	ExpiresAtMs int64  `json:"expires_at_ms"`
}

type ApplyRequest struct {
	RelayTarget     string                  `json:"relay_target,omitempty"`
	NodeID          string                  `json:"node_id"`
	PublicKeyBase64 string                  `json:"public_key"`
	Nonce           string                  `json:"nonce"`
	Registration    config.NodeRegistration `json:"registration"`
	SignatureBase64 string                  `json:"signature"`
}

type StatusRequest struct {
	RelayTarget     string `json:"relay_target,omitempty"`
	NodeID          string `json:"node_id"`
	PublicKeyBase64 string `json:"public_key"`
	Nonce           string `json:"nonce"`
	SignatureBase64 string `json:"signature"`
}

type NodeStatusResponse struct {
	NodeID           string                   `json:"node_id"`
	Status           string                   `json:"status"`
	Code             string                   `json:"code,omitempty"`
	MaxClients       int                      `json:"max_clients"`
	Approved         *config.NodeRegistration `json:"approved,omitempty"`
	Draft            *config.NodeRegistration `json:"draft,omitempty"`
	HasPendingUpdate bool                     `json:"has_pending_update,omitempty"`
	RejectReason     string                   `json:"reject_reason,omitempty"`
	BanReason        string                   `json:"ban_reason,omitempty"`
	Updated          bool                     `json:"updated,omitempty"`
	Error            string                   `json:"error,omitempty"`
	RetryAfterSec    int64                    `json:"retry_after_sec,omitempty"`
}

type TunnelChallengeMsg struct {
	Type    string `json:"type"`
	Version int    `json:"version"`
	Nonce   string `json:"nonce"`
}

type TunnelAuthMsg struct {
	Type            string `json:"type"`
	Version         int    `json:"version"`
	RelayTarget     string `json:"relay_target,omitempty"`
	NodeID          string `json:"node_id"`
	PublicKeyBase64 string `json:"public_key"`
	Nonce           string `json:"nonce"`
	SignatureBase64 string `json:"signature"`
}

type TunnelReadyMsg struct {
	Type       string `json:"type"`
	Code       string `json:"code,omitempty"`
	NodeName   string `json:"node_name,omitempty"`
	MaxClients int    `json:"max_clients,omitempty"`
	Error      string `json:"error,omitempty"`
}

// RelayTargetFromURL нормализует целевой хост релея из URL для привязки подписей (без межрелейного replay).
func RelayTargetFromURL(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	u, err := url.Parse(trimmed)
	if err != nil || u.Host == "" {
		return strings.ToLower(trimmed)
	}
	return CanonicalRelayHost(u.Host, u.Scheme)
}

// CanonicalRelayHost нормализует HTTP Host / URL host, убирая стандартный порт 80/443.
func CanonicalRelayHost(host, scheme string) string {
	h := strings.ToLower(strings.TrimSpace(host))
	switch strings.ToLower(strings.TrimSpace(scheme)) {
	case "https", "wss":
		h = strings.TrimSuffix(h, ":443")
	case "http", "ws":
		h = strings.TrimSuffix(h, ":80")
	}
	return h
}

// NormalizeRelayTarget normalizes either a full relay URL (ws/wss/http/https) or a bare host[:port] value.
func NormalizeRelayTarget(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	if strings.Contains(trimmed, "://") {
		return RelayTargetFromURL(trimmed)
	}
	trimmed = strings.TrimRight(trimmed, "/")
	return CanonicalRelayHost(trimmed, "wss")
}

func SignApplyPayload(relayTarget, nonce, nodeID, regHash string) []byte {
	return []byte(fmt.Sprintf("graffiti-relay-apply-v2\x00%s\x00%s\x00%s\x00%s", relayTarget, nonce, nodeID, regHash))
}

func SignStatusPayload(relayTarget, nonce, nodeID string) []byte {
	return []byte(fmt.Sprintf("graffiti-relay-status-v2\x00%s\x00%s\x00%s", relayTarget, nonce, nodeID))
}

func SignTunnelAuthPayload(relayTarget string, nonce []byte, nodeID string) []byte {
	sum := sha256.Sum256(nonce)
	return []byte(fmt.Sprintf("graffiti-tunnel-auth-v2\x00%s\x00%x\x00%s", relayTarget, sum[:], nodeID))
}
