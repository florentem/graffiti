package ws

import (
	"context"
	"errors"

	"github.com/coder/websocket"

	"graffiti-server/internal/e2e"
)

var errNonBinaryMessage = errors.New("expected binary WebSocket frames")

// FrameConn абстрагирует двунаправленный поток бинарных фреймов (прямой WebSocket или поток через туннель релея).
type FrameConn interface {
	ReadFrame(ctx context.Context) ([]byte, error)
	WriteFrame(ctx context.Context, data []byte) error
	Close(code websocket.StatusCode, reason string) error
	CloseNow() error
}

type wsFrameConn struct {
	conn *websocket.Conn
}

func newWSFrameConn(conn *websocket.Conn) FrameConn {
	return &wsFrameConn{conn: conn}
}

func (w *wsFrameConn) ReadFrame(ctx context.Context) ([]byte, error) {
	msgType, data, err := w.conn.Read(ctx)
	if err != nil {
		return nil, err
	}
	if msgType != websocket.MessageBinary {
		return nil, errNonBinaryMessage
	}
	return data, nil
}

func (w *wsFrameConn) WriteFrame(ctx context.Context, data []byte) error {
	return w.conn.Write(ctx, websocket.MessageBinary, data)
}

func (w *wsFrameConn) Close(code websocket.StatusCode, reason string) error {
	return w.conn.Close(code, e2e.TruncateCloseReason(reason))
}

func (w *wsFrameConn) CloseNow() error {
	return w.conn.CloseNow()
}
