package protocol

import (
	"bytes"
	"strings"
	"testing"
)

func TestWhitelistEncodeDecodeRoundtrip(t *testing.T) {
	reqFrame := EncodeWhitelist(42, WhitelistMsg{
		Action:     AdminActionAdd,
		TargetName: "Notch",
	})
	frame, err := DecodeFrame(reqFrame)
	if err != nil {
		t.Fatalf("DecodeFrame request: %v", err)
	}
	if frame.Version != ProtocolVersion || frame.Type != MsgWhitelist || frame.RequestID != 42 {
		t.Fatalf("unexpected request header: %+v", frame)
	}
	decodedReq, err := DecodeWhitelist(frame.Payload)
	if err != nil {
		t.Fatalf("DecodeWhitelist: %v", err)
	}
	if decodedReq.Action != AdminActionAdd || decodedReq.TargetName != "Notch" {
		t.Fatalf("unexpected decoded request: %+v", decodedReq)
	}

	u1 := [16]byte{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16}
	u2 := [16]byte{16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1}
	ackFrame := EncodeWhitelistAck(77, WhitelistAckMsg{
		Action:        AdminActionList,
		Changed:       true,
		TargetUUID:    u1,
		TargetName:    "Alex",
		KickedClients: 3,
		Entries: []WhitelistEntryWire{
			{UUID: u1, Name: "Alex"},
			{UUID: u2, Name: "Steve"},
		},
	})
	f2, err := DecodeFrame(ackFrame)
	if err != nil {
		t.Fatalf("DecodeFrame ack: %v", err)
	}
	if f2.Type != MsgWhitelistAck || f2.RequestID != 77 {
		t.Fatalf("unexpected ack header: %+v", f2)
	}
	ack, err := DecodeWhitelistAck(f2.Payload)
	if err != nil {
		t.Fatalf("DecodeWhitelistAck: %v", err)
	}
	if ack.Action != AdminActionList || !ack.Changed || ack.TargetUUID != u1 || ack.TargetName != "Alex" || ack.KickedClients != 3 {
		t.Fatalf("unexpected ack fields: %+v", ack)
	}
	if len(ack.Entries) != 2 || ack.Entries[0].UUID != u1 || ack.Entries[0].Name != "Alex" || ack.Entries[1].UUID != u2 || ack.Entries[1].Name != "Steve" {
		t.Fatalf("unexpected ack entries: %+v", ack.Entries)
	}
}

func TestMirrorEncodeDecodeRoundtrip(t *testing.T) {
	reqFrame := EncodeMirror(99, MirrorMsg{
		Action:     AdminActionRemove,
		RemoveAll:  false,
		ServerName: "pepeland",
		Addresses:  []string{"play.pepeland.net", "mc.pepeland.net:25565"},
	})
	frame, err := DecodeFrame(reqFrame)
	if err != nil {
		t.Fatalf("DecodeFrame mirror request: %v", err)
	}
	if frame.Type != MsgMirror || frame.RequestID != 99 {
		t.Fatalf("unexpected mirror header: %+v", frame)
	}
	req, err := DecodeMirror(frame.Payload)
	if err != nil {
		t.Fatalf("DecodeMirror: %v", err)
	}
	if req.Action != AdminActionRemove || req.RemoveAll || req.ServerName != "pepeland" || len(req.Addresses) != 2 || req.Addresses[1] != "mc.pepeland.net:25565" {
		t.Fatalf("unexpected mirror request: %+v", req)
	}

	ackFrame := EncodeMirrorAck(100, MirrorAckMsg{
		Action:          AdminActionRemove,
		Changed:         true,
		RemoveAll:       true,
		TargetServer:    "pepeland",
		Addresses:       []string{"play.pepeland.net:25565"},
		AffectedClients: 2,
		Servers: []MirrorServerWire{
			{Name: "survival", Addresses: []string{"play.survival.org:25565"}},
		},
	})
	f2, err := DecodeFrame(ackFrame)
	if err != nil {
		t.Fatalf("DecodeFrame mirror ack: %v", err)
	}
	if f2.Type != MsgMirrorAck || f2.RequestID != 100 {
		t.Fatalf("unexpected mirror ack header: %+v", f2)
	}
	ack, err := DecodeMirrorAck(f2.Payload)
	if err != nil {
		t.Fatalf("DecodeMirrorAck: %v", err)
	}
	if ack.Action != AdminActionRemove || !ack.Changed || !ack.RemoveAll || ack.TargetServer != "pepeland" || ack.AffectedClients != 2 {
		t.Fatalf("unexpected mirror ack: %+v", ack)
	}
	if len(ack.Addresses) != 1 || ack.Addresses[0] != "play.pepeland.net:25565" {
		t.Fatalf("unexpected mirror ack addresses: %+v", ack.Addresses)
	}
	if len(ack.Servers) != 1 || ack.Servers[0].Name != "survival" || len(ack.Servers[0].Addresses) != 1 {
		t.Fatalf("unexpected mirror ack servers: %+v", ack.Servers)
	}
}

func TestAdminCodecRejectsMalformedPayloads(t *testing.T) {
	if _, err := DecodeWhitelist([]byte{99, 0, 0}); err == nil {
		t.Fatal("expected error for invalid whitelist action")
	}
	validWL := EncodeWhitelist(1, WhitelistMsg{Action: AdminActionList})
	fWL, _ := DecodeFrame(validWL)
	if _, err := DecodeWhitelist(append(fWL.Payload, 0x01)); err == nil || !strings.Contains(err.Error(), "trailing bytes") {
		t.Fatalf("expected trailing bytes error, got %v", err)
	}

	if _, err := DecodeMirror([]byte{42, 0, 0, 0, 0, 0}); err == nil {
		t.Fatal("expected error for invalid mirror action")
	}
	validMirror := EncodeMirror(1, MirrorMsg{Action: AdminActionList})
	fM, _ := DecodeFrame(validMirror)
	if _, err := DecodeMirror(append(fM.Payload, 0xff)); err == nil || !strings.Contains(err.Error(), "trailing bytes") {
		t.Fatalf("expected trailing bytes error, got %v", err)
	}

	// Over-limit address count must be rejected before allocating.
	var over bytes.Buffer
	over.WriteByte(AdminActionAdd)
	over.WriteByte(0)
	over.Write([]byte{0, 4, 't', 'e', 's', 't'})
	over.Write([]byte{0x00, 0x41}) // 65 > maxMirrorInputCnt (64)
	if _, err := DecodeMirror(over.Bytes()); err == nil {
		t.Fatal("expected error when mirror address count exceeds limit")
	}

	// EncodeMirrorAck truncates lists > maxMirrorInputCnt (64) so server acks always decode cleanly.
	many := make([]string, 70)
	for i := range many {
		many[i] = "mirror.example:25565"
	}
	cappedFrame := EncodeMirrorAck(101, MirrorAckMsg{
		Action:       AdminActionList,
		TargetServer: "srv",
		Addresses:    many,
		Servers:      []MirrorServerWire{{Name: "srv", Addresses: many}},
	})
	cf, err := DecodeFrame(cappedFrame)
	if err != nil {
		t.Fatalf("DecodeFrame capped ack: %v", err)
	}
	cappedAck, err := DecodeMirrorAck(cf.Payload)
	if err != nil {
		t.Fatalf("DecodeMirrorAck capped ack: %v", err)
	}
	if len(cappedAck.Addresses) != 64 || len(cappedAck.Servers[0].Addresses) != 64 {
		t.Fatalf("expected capped mirror lists length 64, got %d / %d", len(cappedAck.Addresses), len(cappedAck.Servers[0].Addresses))
	}

	// DecodeWorldContext rejects invalid / control-char dimension IDs.
	badWC := EncodeFrame(MsgWorldContext, 5, append([]byte{0, 1, 'a', 0, 5, 'a', ':', 'b', '\n', 'c'}, make([]byte, 20)...))
	bwf, _ := DecodeFrame(badWC)
	if _, err := DecodeWorldContext(bwf.Payload, 64); err == nil {
		t.Fatal("expected error for control character in dimension_id")
	}
}
