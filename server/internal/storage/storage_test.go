package storage

import (
	"bytes"
	"compress/zlib"
	"context"
	"errors"
	"path/filepath"
	"strings"
	"testing"
)

func makeCompressedRGBA(res int, alpha byte, nonBinary bool) []byte {
	raw := make([]byte, res*res*4)
	for i := 0; i < len(raw); i += 4 {
		// GRASS HIGH (0x7FB238 * 255 / 255 = 127, 178, 56).
		raw[i] = 127
		raw[i+1] = 178
		raw[i+2] = 56
		raw[i+3] = alpha
	}
	if nonBinary && len(raw) >= 4 {
		raw[3] = 127
	}
	var b bytes.Buffer
	zw := zlib.NewWriter(&b)
	_, _ = zw.Write(raw)
	_ = zw.Close()
	return b.Bytes()
}

func TestMigrationsAndIndexes(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	var ver int
	if err := st.db.QueryRowContext(ctx, `SELECT MAX(version) FROM schema_version`).Scan(&ver); err != nil {
		t.Fatalf("query schema_version: %v", err)
	}
	if ver != 2 {
		t.Fatalf("ожидалась версия схемы 2, получено %d", ver)
	}

	// Проверяем, что выборка по author_uuid использует индекс idx_drawings_author_uuid.
	rows, err := st.db.QueryContext(ctx, `EXPLAIN QUERY PLAN SELECT id FROM drawings WHERE author_uuid = 'u1' AND deleted_at IS NULL`)
	if err != nil {
		t.Fatalf("EXPLAIN author_uuid: %v", err)
	}
	defer func() { _ = rows.Close() }()
	var plan strings.Builder
	for rows.Next() {
		var a, b, c int
		var detail string
		_ = rows.Scan(&a, &b, &c, &detail)
		plan.WriteString(detail)
	}
	if !strings.Contains(plan.String(), "idx_drawings_author_uuid") {
		t.Fatalf("ожидалось использование idx_drawings_author_uuid, план: %s", plan.String())
	}
}

func TestPaperPerDimensionExternalWorldIDAndMultiverse(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "paper.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	// Overworld на Paper (preferDefaultWorld=false) -> новый backend B1.
	overRes, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "paper-net",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:101",
		ViaLogin:          true,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("overworld resolve: %v", err)
	}

	// Игрок заходит в Nether (Respawn на том же бэкенде, другой externalWorldId=102) -> должен остаться на B1!
	netherRes, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "paper-net",
		DimensionID:       "minecraft:the_nether",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:102",
		ViaLogin:          false,
		PreviousBackendID: overRes.BackendID,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("nether resolve: %v", err)
	}
	if netherRes.BackendID != overRes.BackendID {
		t.Fatalf("Nether с отдельным externalWorldId расколол бэкенд: over=%d nether=%d", overRes.BackendID, netherRes.BackendID)
	}

	// Второй мир того же измерения minecraft:overworld (Multiverse resource_world, extId=104) -> должен получить отдельный backend B2!
	resWorld, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "paper-net",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:104",
		ViaLogin:          false,
		PreviousBackendID: overRes.BackendID,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("resource world resolve: %v", err)
	}
	if resWorld.BackendID == overRes.BackendID {
		t.Fatalf("второй Overworld (Multiverse) должен был получить отдельный backend_id, но остался %d", resWorld.BackendID)
	}
}

func TestFingerprintConflictSplitAndReservedLowEntropy(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "fp.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	// Инициализируем первый мир без externalWorldId.
	var fps1 []ChunkFingerprint
	for i := int32(0); i < 15; i++ {
		fps1 = append(fps1, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: int64(1000 + i)})
	}
	res1, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "proxy",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     777,
		ViaLogin:          true,
		Fingerprints:      fps1,
		MatchThreshold:    10,
		MismatchThreshold: 5,
	})
	if err != nil {
		t.Fatalf("res1: %v", err)
	}

	// Low-entropy отпечатки (1) и unknown (0) НЕ должны конфликтовать с существующим бэкендом.
	var lowEntropy []ChunkFingerprint
	for i := int32(0); i < 15; i++ {
		lowEntropy = append(lowEntropy, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: 1})
	}
	resLow, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "proxy",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     777,
		ViaLogin:          true,
		Fingerprints:      lowEntropy,
		MatchThreshold:    10,
		MismatchThreshold: 5,
	})
	if err != nil {
		t.Fatalf("resLow: %v", err)
	}
	if resLow.BackendID != res1.BackendID {
		t.Fatalf("low-entropy (hash=1) не должен вызывать раскол: got %d want %d", resLow.BackendID, res1.BackendID)
	}

	// Другой мир с тем же biomeZoomSeed и конфликтующими чанками -> должен отделиться!
	var fps2 []ChunkFingerprint
	for i := int32(0); i < 10; i++ {
		fps2 = append(fps2, ChunkFingerprint{ChunkX: i, ChunkZ: 0, Hash: int64(9000 + i)})
	}
	res2, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "proxy",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     777,
		ViaLogin:          true,
		Fingerprints:      fps2,
		MatchThreshold:    10,
		MismatchThreshold: 5,
	})
	if err != nil {
		t.Fatalf("res2: %v", err)
	}
	if res2.BackendID == res1.BackendID {
		t.Fatalf("ожидался новый backend при конфликте отпечатков, но остался %d", res1.BackendID)
	}
}

func TestCreateDrawingValidationLimitsAndMerge(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "drawings.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx1, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "srv",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     1,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("wctx1: %v", err)
	}

	// Отклонение полупрозрачной альфы (127).
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx1.ServerID,
		BackendID:            wctx1.BackendID,
		DimensionID:          wctx1.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 10,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{{
			BlockX: 10, BlockY: 64, BlockZ: -5, SurfaceID: 0, Face: 2,
			QuadVerts:   MakeUnitFaceQuadVerts(2),
			TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 99,
			Texels: makeCompressedRGBA(16, 255, true),
		}},
	})
	if !errors.Is(err, ErrInvalidLayerData) {
		t.Fatalf("ожидалась ErrInvalidLayerData при альфе=127, получено %v", err)
	}

	// Создаём 8 слоёв на одну грань, 9-й должен быть отклонён.
	validBlob := makeCompressedRGBA(16, 255, false)
	for i := 0; i < 8; i++ {
		res, err := st.CreateDrawing(ctx, CreateDrawingParams{
			AuthorUUID:           "11111111-1111-1111-1111-111111111111",
			AuthorName:           "Alex",
			ServerID:             wctx1.ServerID,
			BackendID:            wctx1.BackendID,
			DimensionID:          wctx1.DimensionID,
			MaxLayersPerDrawing:  10,
			MaxTexelsPerDrawing:  10000,
			MaxDrawingsPerPlayer: 20,
			MaxTexelsPerPlayer:   100000,
			MaxLayersPerFace:     8,
			MinResolution:        1,
			MaxResolution:        64,
			Layers: []LayerInput{{
				BlockX: -1, BlockY: 64, BlockZ: -1, SurfaceID: 1, Face: 1,
				QuadVerts:   MakeUnitFaceQuadVerts(1),
				TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 555,
				Texels: validBlob,
			}},
		})
		if err != nil {
			t.Fatalf("CreateDrawing #%d: %v", i, err)
		}
		if res.Seq != int64(i+1) {
			t.Fatalf("ожидался seq=%d, получено %d", i+1, res.Seq)
		}
	}

	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx1.ServerID,
		BackendID:            wctx1.BackendID,
		DimensionID:          wctx1.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 20,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{{
			BlockX: -1, BlockY: 64, BlockZ: -1, SurfaceID: 1, Face: 1,
			QuadVerts:   MakeUnitFaceQuadVerts(1),
			TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 555,
			Texels: validBlob,
		}},
	})
	if !errors.Is(err, ErrLimitLayersPerFace) {
		t.Fatalf("ожидалась ErrLimitLayersPerFace на 9-м слое, получено %v", err)
	}

	// Запрос по чанку (-1 >> 4 == -1).
	layers, err := st.QueryLayersInChunks(ctx, wctx1.ServerID, wctx1.BackendID, wctx1.DimensionID, -1, -1, -1, -1)
	if err != nil || len(layers) != 8 {
		t.Fatalf("QueryLayersInChunks: len=%d err=%v", len(layers), err)
	}

	// Создаём второй бэкенд, рисуем там и объединяем его в первый.
	wctx2, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "srv",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     2,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("wctx2: %v", err)
	}
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "22222222-2222-2222-2222-222222222222",
		AuthorName:           "Steve",
		ServerID:             wctx2.ServerID,
		BackendID:            wctx2.BackendID,
		DimensionID:          wctx2.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 20,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{{
			BlockX: 5, BlockY: 70, BlockZ: 5, SurfaceID: 0, Face: 0,
			QuadVerts:   MakeUnitFaceQuadVerts(0),
			TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 16, BlockHash: 777,
			Texels: validBlob,
		}},
	})
	if err != nil {
		t.Fatalf("CreateDrawing wctx2: %v", err)
	}

	moved, err := st.MergeBackends(ctx, wctx2.BackendID, wctx1.BackendID)
	if err != nil || moved != 1 {
		t.Fatalf("MergeBackends: moved=%d err=%v", moved, err)
	}
	mergedLayers, err := st.QueryLayersInChunks(ctx, wctx1.ServerID, wctx1.BackendID, wctx1.DimensionID, -1, 1, -1, 1)
	if err != nil || len(mergedLayers) != 9 {
		t.Fatalf("после merge ожидалось 9 слоёв, получено %d (err=%v)", len(mergedLayers), err)
	}
	if mergedLayers[8].Seq != 9 {
		t.Fatalf("ожидался перенумерованный seq=9, получено %d", mergedLayers[8].Seq)
	}
}

func TestExternalWorldIDAliasBySeedAndChunkMatch(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "test.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	fps := make([]ChunkFingerprint, 0, 15)
	for i := 0; i < 15; i++ {
		fps = append(fps, ChunkFingerprint{ChunkX: int32(i), ChunkZ: int32(i * 2), Hash: int64(5000 + i)})
	}

	first, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "pepeland",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "worldinfo:594479898",
		ViaLogin:          true,
		Fingerprints:      fps,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("first ResolveWorldContext: %v", err)
	}

	// Второй игрок (или апгрейд) приходит в тот же мир по каналу xaero с другим внешним ID,
	// но тем же biomeZoomSeed и совпадающими отпечатками чанков.
	second, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "pepeland",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     424242,
		ExternalWorldID:   "xaero:-696316760",
		ViaLogin:          true,
		Fingerprints:      fps,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("second ResolveWorldContext: %v", err)
	}
	if second.BackendID != first.BackendID {
		t.Fatalf("ожидалось объединение алиасов worldinfo/xaero в один backend_id=%d, получено %d (%s)",
			first.BackendID, second.BackendID, second.ResolutionMethod)
	}
	if second.ResolutionMethod != "external_id_seed_chunk_alias" {
		t.Fatalf("ожидался метод external_id_seed_chunk_alias, получено %s", second.ResolutionMethod)
	}
}

func TestNonCubeModelSurfacesSlabAndFence(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "test_models.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "pepeland",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     101,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	makeRect := func(w, h int) []byte {
		raw := make([]byte, w*h*4)
		// FIRE HIGH (255, 0, 0) — разрешённый мапарт-цвет.
		raw[0] = 255
		raw[1] = 0
		raw[2] = 0
		raw[3] = 255
		var buf bytes.Buffer
		zw := zlib.NewWriter(&buf)
		_, _ = zw.Write(raw)
		_ = zw.Close()
		return buf.Bytes()
	}

	slabBlob := makeRect(16, 8)
	fenceBlob := makeRect(4, 16)
	res, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx.ServerID,
		BackendID:            wctx.BackendID,
		DimensionID:          wctx.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 20,
		MaxTexelsPerPlayer:   100000,
		MaxLayersPerFace:     8,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{
			{
				BlockX: 12, BlockY: 65, BlockZ: -8, SurfaceID: 0, Face: 2,
				QuadVerts:   MakeUnitFaceQuadVerts(2),
				TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 16, Height: 8, BlockHash: 9001,
				Texels: slabBlob,
			},
			{
				BlockX: 12, BlockY: 65, BlockZ: -8, SurfaceID: 3, Face: 2,
				QuadVerts:   MakeUnitFaceQuadVerts(2),
				TexelFormat: TexelFormatRGBA8BinaryAlpha, Width: 4, Height: 16, BlockHash: 9001,
				Texels: fenceBlob,
			},
		},
	})
	if err != nil {
		t.Fatalf("CreateDrawing multi-surface: %v", err)
	}
	if len(res.StoredLayers) != 2 {
		t.Fatalf("ожидалось 2 поверхности модели в одном блоке, получено %d", len(res.StoredLayers))
	}

	// Проверяем, что 4-й недоступный тон мапартов (135/255) и произвольный RGB-цвет отклоняются.
	invalidColors := [][3]byte{
		{uint8((0x7F * 135) / 255), uint8((0xB2 * 135) / 255), uint8((0x38 * 135) / 255)}, // GRASS LOWEST (4-й тон!)
		{12, 34, 56}, // произвольный RGB вне палитры
	}
	for _, rgb := range invalidColors {
		raw := make([]byte, 16*16*4)
		raw[0], raw[1], raw[2], raw[3] = rgb[0], rgb[1], rgb[2], 255
		var b bytes.Buffer
		zw := zlib.NewWriter(&b)
		_, _ = zw.Write(raw)
		_ = zw.Close()
		_, err := st.CreateDrawing(ctx, CreateDrawingParams{
			AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
			ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
			MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 20, MaxTexelsPerPlayer: 100000,
			MaxLayersPerFace: 8, MinResolution: 1, MaxResolution: 64,
			Layers: []LayerInput{{
				BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
				QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
				Width: 16, Height: 16, BlockHash: 1, Texels: b.Bytes(),
			}},
		})
		if !errors.Is(err, ErrInvalidLayerData) {
			t.Fatalf("ожидалась ErrInvalidLayerData для запрещённого цвета %v, получено %v", rgb, err)
		}
	}
}

func TestDeleteDrawingSoftDeletesAllLayersAndFreesQuotas(t *testing.T) {
	ctx := context.Background()
	st, err := Open(ctx, filepath.Join(t.TempDir(), "delete.db"))
	if err != nil {
		t.Fatalf("Open: %v", err)
	}
	defer func() { _ = st.Close() }()

	wctx, err := st.ResolveWorldContext(ctx, WorldContextRequest{
		ServerName:        "srv",
		DimensionID:       "minecraft:overworld",
		BiomeZoomSeed:     42,
		MatchThreshold:    10,
		MismatchThreshold: 100,
	})
	if err != nil {
		t.Fatalf("ResolveWorldContext: %v", err)
	}

	blob := makeCompressedRGBA(16, 255, false)
	created, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID:           "11111111-1111-1111-1111-111111111111",
		AuthorName:           "Alex",
		ServerID:             wctx.ServerID,
		BackendID:            wctx.BackendID,
		DimensionID:          wctx.DimensionID,
		MaxLayersPerDrawing:  10,
		MaxTexelsPerDrawing:  10000,
		MaxDrawingsPerPlayer: 1,
		MaxTexelsPerPlayer:   1000,
		MaxLayersPerFace:     1,
		MinResolution:        1,
		MaxResolution:        64,
		Layers: []LayerInput{
			{
				BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
				QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
				Width: 16, Height: 16, BlockHash: 1, Texels: blob,
			},
			{
				BlockX: 2, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
				QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
				Width: 16, Height: 16, BlockHash: 1, Texels: blob,
			},
		},
	})
	if err != nil {
		t.Fatalf("CreateDrawing: %v", err)
	}

	// Повторная попытка создания до удаления упирается в лимит MaxDrawingsPerPlayer=1.
	_, err = st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 1, MaxTexelsPerPlayer: 1000,
		MaxLayersPerFace: 1, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	})
	if !errors.Is(err, ErrLimitDrawings) {
		t.Fatalf("ожидалась ErrLimitDrawings, получено %v", err)
	}

	// Удаление в чужом измерении не должно находить рисунок.
	if _, err := st.DeleteDrawing(ctx, created.DrawingID, "99999999-9999-9999-9999-999999999999", true, wctx.ServerID, wctx.BackendID, "minecraft:the_nether"); !errors.Is(err, ErrDrawingNotFound) {
		t.Fatalf("ожидалась ErrDrawingNotFound в чужом измерении, получено %v", err)
	}

	// Non-admin cannot delete another player's drawing.
	if _, err := st.DeleteDrawing(ctx, created.DrawingID, "99999999-9999-9999-9999-999999999999", false, wctx.ServerID, wctx.BackendID, wctx.DimensionID); !errors.Is(err, ErrDeleteForbidden) {
		t.Fatalf("expected ErrDeleteForbidden for non-owner non-admin, got %v", err)
	}

	// Author can self-delete their own drawing when allowAnyAuthor=false.
	selfDelRes, err := st.DeleteDrawing(ctx, created.DrawingID, "11111111-1111-1111-1111-111111111111", false, wctx.ServerID, wctx.BackendID, wctx.DimensionID)
	if err != nil {
		t.Fatalf("self DeleteDrawing: %v", err)
	}
	if selfDelRes.DrawingID != created.DrawingID || selfDelRes.AuthorName != "Alex" {
		t.Fatalf("unexpected self DeleteDrawingResult: %+v", selfDelRes)
	}

	// Повторное удаление возвращает ErrDrawingNotFound.
	if _, err := st.DeleteDrawing(ctx, created.DrawingID, "99999999-9999-9999-9999-999999999999", true, wctx.ServerID, wctx.BackendID, wctx.DimensionID); !errors.Is(err, ErrDrawingNotFound) {
		t.Fatalf("ожидалась ErrDrawingNotFound при повторном удалении, получено %v", err)
	}

	active, err := st.QueryLayersInChunks(ctx, wctx.ServerID, wctx.BackendID, wctx.DimensionID, 0, 0, 0, 0)
	if err != nil || len(active) != 0 {
		t.Fatalf("после удаления слоёв не должно остаться, len=%d err=%v", len(active), err)
	}

	// Лимит и грань освобождены; админ также может удалить чужой рисунок (allowAnyAuthor=true).
	recreated, err := st.CreateDrawing(ctx, CreateDrawingParams{
		AuthorUUID: "11111111-1111-1111-1111-111111111111", AuthorName: "Alex",
		ServerID: wctx.ServerID, BackendID: wctx.BackendID, DimensionID: wctx.DimensionID,
		MaxLayersPerDrawing: 10, MaxTexelsPerDrawing: 10000, MaxDrawingsPerPlayer: 1, MaxTexelsPerPlayer: 1000,
		MaxLayersPerFace: 1, MinResolution: 1, MaxResolution: 64,
		Layers: []LayerInput{{
			BlockX: 1, BlockY: 64, BlockZ: 1, SurfaceID: 0, Face: 2,
			QuadVerts: MakeUnitFaceQuadVerts(2), TexelFormat: TexelFormatRGBA8BinaryAlpha,
			Width: 16, Height: 16, BlockHash: 1, Texels: blob,
		}},
	})
	if err != nil || recreated.Seq != 2 {
		t.Fatalf("после удаления должен создаться seq=2 без конфликта: res=%+v err=%v", recreated, err)
	}

	adminDelRes, err := st.DeleteDrawing(ctx, recreated.DrawingID, "99999999-9999-9999-9999-999999999999", true, wctx.ServerID, wctx.BackendID, wctx.DimensionID)
	if err != nil || adminDelRes.DrawingID != recreated.DrawingID {
		t.Fatalf("admin DeleteDrawing failed: res=%+v err=%v", adminDelRes, err)
	}
}
