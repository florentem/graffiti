package protocol

import (
	"bytes"
	"encoding/binary"
	"testing"
)

func TestE2EAndAuthChallengeCodecs(t *testing.T) {
	var ecdhPub [32]byte
	for i := range ecdhPub {
		ecdhPub[i] = byte(i + 1)
	}
	var rnd [16]byte
	for i := range rnd {
		rnd[i] = byte(0xa0 + i)
	}

	initFrame, err := DecodeFrame(EncodeE2EInit(1, E2EInitMsg{
		ClientEcdhPub: ecdhPub,
		ClientRandom:  rnd,
		RoomCode:      "K7M4P2",
		MinVersion:    ProtocolMinVersion,
		MaxVersion:    ProtocolVersion,
	}))
	if err != nil {
		t.Fatalf("DecodeFrame E2EInit: %v", err)
	}
	decodedInit, err := DecodeE2EInitWithVersion(initFrame.Version, initFrame.Payload)
	if err != nil {
		t.Fatalf("DecodeE2EInitWithVersion: %v", err)
	}
	if decodedInit.ClientEcdhPub != ecdhPub || decodedInit.ClientRandom != rnd || decodedInit.RoomCode != "K7M4P2" ||
		decodedInit.MinVersion != ProtocolMinVersion || decodedInit.MaxVersion != ProtocolVersion {
		t.Fatalf("unexpected decoded E2EInit: %+v", decodedInit)
	}

	var sig [64]byte
	sig[0] = 0x55
	sig[63] = 0xaa
	respFrame, err := DecodeFrame(EncodeE2EResponse(42, E2EResponseMsg{
		NodePubKey:       ecdhPub,
		ServerEcdhPub:    ecdhPub,
		ServerRandom:     rnd,
		Signature:        sig,
		SelectedVersion:  ProtocolVersion,
		ServerMinVersion: ProtocolMinVersion,
		ServerMaxVersion: ProtocolVersion,
	}))
	if err != nil {
		t.Fatalf("DecodeFrame E2EResponse: %v", err)
	}
	if respFrame.Version != ProtocolVersion || respFrame.Type != MsgE2EResponse || len(respFrame.Payload) != 32+32+16+64+6 {
		t.Fatalf("unexpected E2EResponse frame: ver=%d type=%d len=%d", respFrame.Version, respFrame.Type, len(respFrame.Payload))
	}

	// Legacy v5 E2EInit/E2EResponse format remains supported.
	var v5Init bytes.Buffer
	v5Init.Write(ecdhPub[:])
	v5Init.Write(rnd[:])
	_ = binary.Write(&v5Init, binary.BigEndian, uint16(6))
	v5Init.WriteString("K7M4P2")
	v5Decoded, err := DecodeE2EInitWithVersion(5, v5Init.Bytes())
	if err != nil || v5Decoded.MinVersion != 5 || v5Decoded.MaxVersion != 5 {
		t.Fatalf("DecodeE2EInitWithVersion v5 failed: %+v err=%v", v5Decoded, err)
	}
	v5RespFrame, err := DecodeFrame(EncodeE2EResponse(42, E2EResponseMsg{
		NodePubKey: ecdhPub, ServerEcdhPub: ecdhPub, ServerRandom: rnd, Signature: sig, SelectedVersion: 5,
	}))
	if err != nil || v5RespFrame.Version != 5 || len(v5RespFrame.Payload) != 32+32+16+64 {
		t.Fatalf("v5 E2EResponse failed: ver=%d len=%d err=%v", v5RespFrame.Version, len(v5RespFrame.Payload), err)
	}

	encFrame, err := DecodeFrame(EncodeEncrypted(0, 99, []byte{1, 2, 3, 4}))
	if err != nil {
		t.Fatalf("DecodeFrame Encrypted: %v", err)
	}
	enc, err := DecodeEncrypted(encFrame.Payload)
	if err != nil || enc.Seq != 99 || !bytes.Equal(enc.Ciphertext, []byte{1, 2, 3, 4}) {
		t.Fatalf("DecodeEncrypted = %+v, %v", enc, err)
	}

	chalFrame, err := DecodeFrame(EncodeAuthChallenge(7, AuthChallengeMsg{
		ServerID:           "srv123",
		ChallengeExpiresAt: 123456,
		NodeName:           "Дом друзей",
	}))
	if err != nil || chalFrame.Type != MsgAuthChallenge {
		t.Fatalf("EncodeAuthChallenge frame error: %v", err)
	}
}
