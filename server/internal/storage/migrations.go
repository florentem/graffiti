package storage

import (
	"context"
	"database/sql"
	"fmt"
	"time"
)

type migration struct {
	version int
	name    string
	sql     string
}

var migrations = []migration{
	{
		version: 1,
		name:    "initial_schema",
		sql: `
CREATE TABLE IF NOT EXISTS servers (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	name TEXT NOT NULL UNIQUE,
	created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS backends (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	server_id INTEGER NOT NULL REFERENCES servers(id),
	name TEXT NOT NULL,
	biome_zoom_seed INTEGER NOT NULL,
	created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_backends_server_seed
	ON backends(server_id, biome_zoom_seed);

-- Привязка (server_id, external_world_id, dimension_id) -> backend_id:
-- позволяет одномуPaper-бэкенду с разными world_id на Overworld/Nether/End
-- разделять общий backend_id, но изолировать разные миры одного измерения (напр. Multiverse).
CREATE TABLE IF NOT EXISTS backend_external_bindings (
	server_id INTEGER NOT NULL REFERENCES servers(id),
	external_world_id TEXT NOT NULL,
	dimension_id TEXT NOT NULL,
	backend_id INTEGER NOT NULL REFERENCES backends(id),
	biome_zoom_seed INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY (server_id, external_world_id, dimension_id)
);

CREATE INDEX IF NOT EXISTS idx_ext_bindings_backend_dim
	ON backend_external_bindings(server_id, backend_id, dimension_id);

CREATE TABLE IF NOT EXISTS backend_fingerprints (
	backend_id INTEGER NOT NULL REFERENCES backends(id),
	dimension_id TEXT NOT NULL,
	chunk_x INTEGER NOT NULL,
	chunk_z INTEGER NOT NULL,
	fingerprint INTEGER NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY (backend_id, dimension_id, chunk_x, chunk_z)
);

CREATE TABLE IF NOT EXISTS backend_non_matching (
	backend_a INTEGER NOT NULL REFERENCES backends(id),
	backend_b INTEGER NOT NULL REFERENCES backends(id),
	PRIMARY KEY (backend_a, backend_b)
);

CREATE TABLE IF NOT EXISTS drawings (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	author_uuid TEXT NOT NULL,
	author_name TEXT NOT NULL,
	server_id INTEGER NOT NULL REFERENCES servers(id),
	backend_id INTEGER NOT NULL REFERENCES backends(id),
	dimension_id TEXT NOT NULL,
	seq INTEGER NOT NULL,
	opaque_texels INTEGER NOT NULL DEFAULT 0,
	created_at INTEGER NOT NULL,
	deleted_at INTEGER,
	deleted_by TEXT
);

CREATE INDEX IF NOT EXISTS idx_drawings_author_uuid
	ON drawings(author_uuid);

CREATE UNIQUE INDEX IF NOT EXISTS idx_drawings_scope_seq
	ON drawings(server_id, backend_id, dimension_id, seq);

CREATE INDEX IF NOT EXISTS idx_drawings_scope_active
	ON drawings(server_id, backend_id, dimension_id, deleted_at, seq);

CREATE TABLE IF NOT EXISTS layers (
	drawing_id INTEGER NOT NULL REFERENCES drawings(id),
	block_x INTEGER NOT NULL,
	block_y INTEGER NOT NULL,
	block_z INTEGER NOT NULL,
	face INTEGER NOT NULL,
	chunk_x INTEGER NOT NULL,
	chunk_z INTEGER NOT NULL,
	texel_format INTEGER NOT NULL DEFAULT 1,
	resolution INTEGER NOT NULL DEFAULT 16,
	texels BLOB NOT NULL,
	block_hash INTEGER NOT NULL,
	PRIMARY KEY (drawing_id, block_x, block_y, block_z, face)
);

CREATE INDEX IF NOT EXISTS idx_layers_chunk_drawing
	ON layers(chunk_x, chunk_z, drawing_id);

CREATE INDEX IF NOT EXISTS idx_layers_block_face
	ON layers(block_x, block_y, block_z, face, drawing_id);
`,
	},
	{
		version: 2,
		name:    "model_surfaces",
		sql: `
-- Расширение слоёв с плоской грани куба до произвольных поверхностей 3D-моделей блоков (BakedQuad).
CREATE TABLE IF NOT EXISTS layers_v2 (
	drawing_id INTEGER NOT NULL REFERENCES drawings(id),
	block_x INTEGER NOT NULL,
	block_y INTEGER NOT NULL,
	block_z INTEGER NOT NULL,
	surface_id INTEGER NOT NULL,
	face INTEGER NOT NULL,
	quad_verts BLOB NOT NULL,
	chunk_x INTEGER NOT NULL,
	chunk_z INTEGER NOT NULL,
	texel_format INTEGER NOT NULL DEFAULT 1,
	width INTEGER NOT NULL DEFAULT 16,
	height INTEGER NOT NULL DEFAULT 16,
	texels BLOB NOT NULL,
	block_hash INTEGER NOT NULL,
	PRIMARY KEY (drawing_id, block_x, block_y, block_z, surface_id)
);

INSERT INTO layers_v2(
	drawing_id, block_x, block_y, block_z, surface_id, face, quad_verts,
	chunk_x, chunk_z, texel_format, width, height, texels, block_hash
)
SELECT
	drawing_id, block_x, block_y, block_z, face, face,
	zeroblob(48),
	chunk_x, chunk_z, texel_format, resolution, resolution, texels, block_hash
FROM layers;

DROP TABLE layers;
ALTER TABLE layers_v2 RENAME TO layers;

CREATE INDEX IF NOT EXISTS idx_layers_chunk_drawing
	ON layers(chunk_x, chunk_z, drawing_id);

CREATE INDEX IF NOT EXISTS idx_layers_block_surface
	ON layers(block_x, block_y, block_z, surface_id, drawing_id);
`,
	},
	{
		version: 3,
		name:    "storage_quotas_and_fingerprint_votes",
		sql: `
ALTER TABLE drawings ADD COLUMN stored_bytes INTEGER NOT NULL DEFAULT 0;

UPDATE drawings
SET stored_bytes = COALESCE(
	(SELECT SUM(LENGTH(l.texels) + LENGTH(l.quad_verts)) FROM layers l WHERE l.drawing_id = drawings.id),
	0
);

CREATE INDEX IF NOT EXISTS idx_drawings_deleted_at
	ON drawings(deleted_at)
	WHERE deleted_at IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_layers_block_drawing
	ON layers(block_x, block_y, block_z, drawing_id);

CREATE TABLE IF NOT EXISTS backend_fingerprint_votes (
	backend_id INTEGER NOT NULL REFERENCES backends(id),
	dimension_id TEXT NOT NULL,
	chunk_x INTEGER NOT NULL,
	chunk_z INTEGER NOT NULL,
	fingerprint INTEGER NOT NULL,
	player_uuid TEXT NOT NULL,
	updated_at INTEGER NOT NULL,
	PRIMARY KEY (backend_id, dimension_id, chunk_x, chunk_z, player_uuid)
);

CREATE INDEX IF NOT EXISTS idx_fp_votes_player
	ON backend_fingerprint_votes(player_uuid, backend_id, updated_at);
`,
	},
}

func applyMigrations(ctx context.Context, db *sql.DB) error {
	if _, err := db.ExecContext(ctx, `
		CREATE TABLE IF NOT EXISTS schema_version (
			version INTEGER PRIMARY KEY,
			name TEXT NOT NULL,
			applied_at INTEGER NOT NULL
		);
	`); err != nil {
		return fmt.Errorf("create schema_version table: %w", err)
	}

	var current int
	if err := db.QueryRowContext(ctx, `SELECT COALESCE(MAX(version), 0) FROM schema_version`).Scan(&current); err != nil {
		return fmt.Errorf("read schema_version: %w", err)
	}

	for _, m := range migrations {
		if m.version <= current {
			continue
		}
		tx, err := db.BeginTx(ctx, nil)
		if err != nil {
			return fmt.Errorf("begin migration v%d: %w", m.version, err)
		}
		if _, err := tx.ExecContext(ctx, m.sql); err != nil {
			_ = tx.Rollback()
			return fmt.Errorf("execute migration v%d (%s): %w", m.version, m.name, err)
		}
		if _, err := tx.ExecContext(ctx,
			`INSERT INTO schema_version(version, name, applied_at) VALUES (?, ?, ?)`,
			m.version, m.name, time.Now().UnixMilli(),
		); err != nil {
			_ = tx.Rollback()
			return fmt.Errorf("record migration v%d: %w", m.version, err)
		}
		if err := tx.Commit(); err != nil {
			return fmt.Errorf("commit migration v%d: %w", m.version, err)
		}
	}
	return nil
}
