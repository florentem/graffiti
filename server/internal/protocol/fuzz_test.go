package protocol

import "testing"

func FuzzDecodeProtocolMessages(f *testing.F) {
	f.Add([]byte{})
	f.Add(EncodeFrame(MsgPing, 1, []byte{0, 0, 0, 0, 0, 0, 0, 1}))
	f.Add(EncodeEncrypted(2, 42, []byte("sealed-payload")))
	f.Add(EncodeE2EInit(3, E2EInitMsg{RoomCode: "ABCDEFGH", MinVersion: 5, MaxVersion: 6}))
	f.Add(EncodeWhitelist(4, WhitelistMsg{Action: AdminActionAdd, TargetName: "Notch"}))
	f.Add(EncodeMirror(5, MirrorMsg{Action: AdminActionAdd, ServerName: "srv", Addresses: []string{"play.example.com"}}))
	f.Add(EncodeWhitelistAck(6, WhitelistAckMsg{
		Action:  AdminActionList,
		Changed: true,
		Entries: []WhitelistEntryWire{{Name: "Alex"}},
	}))
	f.Add(EncodeMirrorAck(7, MirrorAckMsg{
		Action:  AdminActionList,
		Servers: []MirrorServerWire{{Name: "srv", Addresses: []string{"a.example.com:25565"}}},
	}))

	f.Fuzz(func(t *testing.T, data []byte) {
		if frame, err := DecodeFrame(data); err == nil {
			_, _ = DecodeE2EInitWithVersion(frame.Version, frame.Payload)
			_, _ = DecodeHelloWithVersion(frame.Version, frame.Payload)
			_, _ = DecodeEncrypted(frame.Payload)
			_, _ = DecodeAuth(frame.Payload)
			_, _ = DecodeWorldContext(frame.Payload, 128)
			_, _ = DecodeChunkFingerprints(frame.Payload, 128)
			_, _ = DecodeSubscribe(frame.Payload)
			_, _ = DecodeCreate(frame.Payload, 64)
			_, _ = DecodeEdit(frame.Payload, 64)
			_, _ = DecodeRestore(frame.Payload)
			_, _ = DecodeDelete(frame.Payload)
			_, _ = DecodePing(frame.Payload)
			_, _ = DecodeWhitelist(frame.Payload)
			_, _ = DecodeWhitelistAck(frame.Payload)
			_, _ = DecodeMirror(frame.Payload)
			_, _ = DecodeMirrorAck(frame.Payload)
		}

		// Also fuzz direct payload decoders without frame wrapper.
		_, _ = DecodeE2EInit(data)
		_, _ = DecodeHello(data)
		_, _ = DecodeEncrypted(data)
		_, _ = DecodeAuth(data)
		_, _ = DecodeWorldContext(data, 128)
		_, _ = DecodeChunkFingerprints(data, 128)
		_, _ = DecodeSubscribe(data)
		_, _ = DecodeCreate(data, 64)
		_, _ = DecodeEdit(data, 64)
		_, _ = DecodeRestore(data)
		_, _ = DecodeDelete(data)
		_, _ = DecodePing(data)
		_, _ = DecodeWhitelist(data)
		_, _ = DecodeWhitelistAck(data)
		_, _ = DecodeMirror(data)
		_, _ = DecodeMirrorAck(data)
	})
}
