package relay

import (
	"testing"

	"graffiti-server/internal/e2e"
)

func FuzzDecodeTunnelFrames(f *testing.F) {
	f.Add([]byte{})
	f.Add(EncodeOpenStream(1, "198.51.100.10"))
	f.Add(EncodeCloseStream(1, 1000, "normal closure"))
	f.Add(EncodeMetaUpdate(64, "My SMP Node"))
	f.Add(EncodeStreamCredit(1, 16))
	f.Add([]byte("ABCDEFGH-1234567890abcdef1234"))

	f.Fuzz(func(t *testing.T, data []byte) {
		if frame, err := DecodeTunnelFrame(data); err == nil {
			_, _ = DecodeOpenStream(frame.Payload)
			_, _, _ = DecodeCloseStream(frame.Payload)
			_, _, _ = DecodeMetaUpdate(frame.Payload)
			_, _ = DecodeStreamCredit(frame.Payload)
		}
		_, _ = DecodeOpenStream(data)
		_, _, _ = DecodeCloseStream(data)
		_, _, _ = DecodeMetaUpdate(data)
		_, _ = DecodeStreamCredit(data)

		text := string(data)
		_, _ = e2e.NormalizeRoomCode(text)
		_, _, _, _ = e2e.ParseInviteCode(text)
	})
}
