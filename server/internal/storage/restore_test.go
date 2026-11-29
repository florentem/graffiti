package storage

import (
	"context"
	"errors"
	"path/filepath"
	"testing"
)

func TestDeletedLogAndRestoreKeepIDSeqAndRespectRightsAndLimits(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "restore.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()
	w, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName: "srv", DimensionID: "minecraft:overworld", BiomeZoomSeed: 42, MatchThreshold: 10, MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}
	const alex = "11111111-1111-1111-1111-111111111111"
	const admin = "99999999-9999-9999-9999-999999999999"
	blob := makeCompressedRGBA(16, 255, false)
	create := func(x int32) CreateDrawingResult {
		res, err := st.CreateDrawing(ctx, CreateDrawingParams{
			AuthorUUID: alex, AuthorName: "Alex", ServerID: w.ServerID, BackendID: w.BackendID, DimensionID: w.DimensionID,
			MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 10, MaxTexelsPerPlayer: 100000,
			MaxLayersPerFace: 1, MinResolution: 1, MaxResolution: 64,
			Layers: []LayerInput{
				{BlockX: x, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2, QuadVerts: MakeUnitFaceQuadVerts(2),
					TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 1, Texels: blob},
				{BlockX: x + 2, BlockY: 66, BlockZ: 1, SurfaceID: 0, Face: 2, QuadVerts: MakeUnitFaceQuadVerts(2),
					TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 1, Texels: blob},
			},
		})
		if err != nil {
			t.Fatalf("CreateDrawing: %v", err)
		}
		return res
	}
	own := create(1)
	byAdmin := create(10)
	if _, err := st.DeleteDrawing(ctx, own.DrawingID, alex, false, w.ServerID, w.BackendID, w.DimensionID); err != nil {
		t.Fatal(err)
	}
	if _, err := st.DeleteDrawing(ctx, byAdmin.DrawingID, admin, true, w.ServerID, w.BackendID, w.DimensionID); err != nil {
		t.Fatal(err)
	}

	world := DeletedFilter{ServerID: w.ServerID, BackendID: w.BackendID, DimensionID: w.DimensionID}
	all, err := st.ListDeletedDrawings(ctx, world, 10)
	if err != nil || len(all) != 2 {
		t.Fatalf("журнал мира: %v %+v", err, all)
	}
	if all[0].ID != byAdmin.DrawingID || all[0].DeletedBy != admin || all[0].Layers != 2 ||
		all[0].MinX != 10 || all[0].MaxX != 12 || all[0].MinY != 64 || all[0].MaxY != 66 {
		t.Fatalf("последнее удаление первым, с габаритами слоёв: %+v", all[0])
	}
	self := world
	self.SelfDeletedBy = alex
	mine, _ := st.ListDeletedDrawings(ctx, self, 10)
	if len(mine) != 1 || mine[0].ID != own.DrawingID {
		t.Fatalf("игрок видит только свои самоудалённые: %+v", mine)
	}
	other := DeletedFilter{ServerID: w.ServerID, BackendID: w.BackendID, DimensionID: "minecraft:the_nether"}
	if list, _ := st.ListDeletedDrawings(ctx, other, 10); len(list) != 0 {
		t.Fatalf("другое измерение не смешивается: %+v", list)
	}

	params := func(id int64, who string, isAdmin bool) RestoreDrawingParams {
		return RestoreDrawingParams{DrawingID: id, RequesterUUID: who, Admin: isAdmin,
			ServerID: w.ServerID, BackendID: w.BackendID, DimensionID: w.DimensionID,
			MaxDrawingsPerPlayer: 10, MaxTexelsPerPlayer: 100000, MaxLayersPerFace: 1}
	}
	if _, err := st.RestoreDrawing(ctx, params(byAdmin.DrawingID, alex, false)); !errors.Is(err, ErrRestoreForbidden) {
		t.Fatalf("удалённое админом игрок не возвращает: %v", err)
	}
	res, err := st.RestoreDrawing(ctx, params(own.DrawingID, alex, false))
	if err != nil {
		t.Fatalf("RestoreDrawing: %v", err)
	}
	if res.DrawingID != own.DrawingID || res.Seq != own.Seq || len(res.StoredLayers) != 2 {
		t.Fatalf("id/seq/слои сохраняются: %+v", res)
	}
	if _, err := st.RestoreDrawing(ctx, params(own.DrawingID, alex, false)); !errors.Is(err, ErrNotDeleted) {
		t.Fatalf("повторное восстановление: %v", err)
	}

	// Пока рисунок был удалён, его поверхность занял другой — лимит 1 слоя на грань не даёт вернуть.
	create(10)
	if _, err := st.RestoreDrawing(ctx, params(byAdmin.DrawingID, admin, true)); !errors.Is(err, ErrLimitLayersPerFace) {
		t.Fatalf("ожидался конфликт лимита слоёв: %v", err)
	}
	if list, _ := st.ListDeletedDrawings(ctx, world, 10); len(list) != 1 {
		t.Fatalf("неудачное восстановление ничего не меняет: %+v", list)
	}
}
