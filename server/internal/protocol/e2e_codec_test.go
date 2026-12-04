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

	var initPayload bytes.Buffer
	initPayload.Write(ecdhPub[:])
	initPayload.Write(rnd[:])
	_ = binary.Write(&initPayload, binary.BigEndian, uint16(6))
	initPayload.WriteString("K7M4P2")

	decodedInit, err := DecodeE2EInit(initPayload.Bytes())
	if err != nil {
		t.Fatalf("DecodeE2EInit: %v", err)
	}
	if decodedInit.ClientEcdhPub != ecdhPub || decodedInit.ClientRandom != rnd || decodedInit.RoomCode != "K7M4P2" {
		t.Fatalf("unexpected decoded E2EInit: %+v", decodedInit)
	}

	var sig [64]byte
	sig[0] = 0x55
	sig[63] = 0xaa
	respFrame, err := DecodeFrame(EncodeE2EResponse(42, E2EResponseMsg{
		NodePubKey:    ecdhPub,
		ServerEcdhPub: ecdhPub,
		ServerRandom:  rnd,
		Signature:     sig,
	}))
	if err != nil {
		t.Fatalf("DecodeFrame E2EResponse: %v", err)
	}
	if respFrame.Version != ProtocolVersion || respFrame.Type != MsgE2EResponse || len(respFrame.Payload) != 32+32+16+64 {
		t.Fatalf("unexpected E2EResponse frame: ver=%d type=%d len=%d", respFrame.Version, respFrame.Type, len(respFrame.Payload))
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
