package storage

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
)

func TestEditDrawingAuthorOnlyKeepsSeqAndRecountsQuotas(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "edit.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 42,
		MatchThreshold: 10, MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	const alex = "11111111-1111-1111-1111-111111111111"
	const steve = "22222222-2222-2222-2222-222222222222"
	blob := makeCompressedRGBA(16, 255, false)
	layer := func(x int32) LayerInput {
		return LayerInput{
			BlockX: x, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}
	}
	created, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: alex, AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 5, MaxTexelsPerPlayer: 512,
		MaxLayersPerFace: 1, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{layer(1), layer(2)},
	})
	if err != nil {
		t.Fatalf("CreateDrawing: %v", err)
	}

	params := func(editor string, layers ...LayerInput) EditDrawingParams {
		return EditDrawingParams{
			DrawingID: created.DrawingID, EditorUUID: editor,
			ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
			Layers: layers, MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxTexelsPerPlayer: 512,
			MaxLayersPerFace: 1, MinResolution: 1, MaxResolution: 64,
		}
	}

	// Чужой (в т.ч. администратор) рисунок редактировать нельзя.
	if _, err := st.EditDrawing(ctx, params(steve, layer(3))); !errors.Is(err, ErrNotDrawingAuthor) {
		t.Fatalf("ожидалась ErrNotDrawingAuthor, получено %v", err)
	}

	// Автор заменяет слои: квота 512 уже занята (2×256), но старая версия не считается, а лимит 1 слоя на
	// поверхность не мешает переписать свою же поверхность (1,64,1).
	res, err := st.EditDrawing(ctx, params(alex, layer(1), layer(3)))
	if err != nil {
		t.Fatalf("EditDrawing: %v", err)
	}
	if res.Seq != created.Seq || res.OpaqueTexels != 512 {
		t.Fatalf("seq/texels: %d/%d, ожидалось %d/512", res.Seq, res.OpaqueTexels, created.Seq)
	}
	got, err := st.QueryLayersInChunks(ctx, wctx.ServerID, wctx.BackendID, wctx.DimensionID, -4, 4, -4, 4)
	if err != nil {
		t.Fatalf("QueryLayersInChunks: %v", err)
	}
	if len(got) != 2 || got[0].BlockX != 1 || got[1].BlockX != 3 || got[0].AuthorUUID != alex || got[0].DrawingID != created.DrawingID {
		t.Fatalf("после правки ожидались слои x=1 и x=3 того же рисунка, получено %+v", got)
	}

	// Сверх квоты игрока правка не проходит и ничего не меняет.
	if _, err := st.EditDrawing(ctx, params(alex, layer(1), layer(3), layer(4))); !errors.Is(err, ErrLimitTexels) {
		t.Fatalf("ожидалась ErrLimitTexels, получено %v", err)
	}
	// Пустая правка — это не правка (клиент предлагает удаление).
	if _, err := st.EditDrawing(ctx, params(alex)); !errors.Is(err, ErrInvalidLayerData) {
		t.Fatalf("ожидалась ErrInvalidLayerData, получено %v", err)
	}

	if _, err := st.DeleteDrawing(ctx, created.DrawingID, alex, false, wctx.ServerID, wctx.BackendID, wctx.DimensionID); err != nil {
		t.Fatalf("DeleteDrawing: %v", err)
	}
	if _, err := st.EditDrawing(ctx, params(alex, layer(1))); !errors.Is(err, ErrDrawingNotFound) {
		t.Fatalf("удалённый рисунок: ожидалась ErrDrawingNotFound, получено %v", err)
	}
}
