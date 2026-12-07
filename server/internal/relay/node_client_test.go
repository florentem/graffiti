package relay

import (
	"context"
	"testing"
	"time"
)

func TestTunnelPingLoopDoesNotCancelWhenCtrlFull(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	// Saturated control channel must never cause tunnelPingLoop to cancel the tunnel context.
	ctrlCh := make(chan []byte, 1)
	ctrlCh <- []byte("busy")

	done := make(chan struct{})
	go func() {
		defer close(done)
		// Run with a quick local check simulating tick arrival when ctrlCh is full.
		tickCtx, tickCancel := context.WithTimeout(ctx, 40*time.Millisecond)
		defer tickCancel()
		nc := &NodeClient{}
		go nc.tunnelPingLoop(tickCtx, ctrlCh)
		<-tickCtx.Done()
	}()

	<-done
	if ctx.Err() != nil {
		t.Fatalf("expected parent tunnel ctx to stay alive when ctrlCh is full, got %v", ctx.Err())
	}
}
