-- B-02: только аддитивный локальный кандидат. V1/V2 и каталог не изменяются.
-- Внешняя authority не создаётся этой миграцией: вызывающий обязан предоставить доверенный контекст.
CREATE TABLE suburban_schedule_revision (
 id uuid PRIMARY KEY,
 tenant_id uuid NOT NULL,
 source_namespace varchar(64) NOT NULL,
 schedule_key varchar(64) NOT NULL,
 source_revision bigint NOT NULL CHECK (source_revision > 0),
 source_digest varchar(80) NOT NULL CHECK (source_digest ~ '^sha256:[0-9a-f]{64}$'),
 pattern_version_id uuid NOT NULL REFERENCES route_pattern_version(id),
 pattern_fingerprint varchar(80) NOT NULL CHECK (pattern_fingerprint ~ '^sha256:[0-9a-f]{64}$'),
 planned_carrier_id uuid NOT NULL REFERENCES legal_entity(id),
 carrier_evidence_reference varchar(255) NOT NULL,
 template_key varchar(64) NOT NULL,
 valid_from date NOT NULL,
 valid_until date NOT NULL,
 timezone varchar(64) NOT NULL,
 state varchar(16) NOT NULL CHECK (state IN ('PUBLISHED','CANCELLED')),
 predecessor_id uuid REFERENCES suburban_schedule_revision(id),
 created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
 CONSTRAINT ck_suburban_schedule_dates CHECK (valid_until > valid_from),
 CONSTRAINT uq_suburban_schedule_revision UNIQUE (tenant_id,source_namespace,schedule_key,source_revision)
);
CREATE INDEX ix_suburban_schedule_latest ON suburban_schedule_revision
 (tenant_id,source_namespace,schedule_key,source_revision DESC);
CREATE TABLE suburban_schedule_stop (
 revision_id uuid NOT NULL REFERENCES suburban_schedule_revision(id),
 occurrence_id uuid NOT NULL REFERENCES stop_occurrence(id),
 sequence_number integer NOT NULL CHECK (sequence_number > 0),
 arrival_time time,
 departure_time time,
 day_offset smallint NOT NULL DEFAULT 0 CHECK(day_offset BETWEEN 0 AND 1),
 PRIMARY KEY(revision_id,occurrence_id),
 UNIQUE(revision_id,sequence_number)
);
CREATE TABLE suburban_schedule_receipt (
 id uuid PRIMARY KEY,
 revision_id uuid NOT NULL UNIQUE REFERENCES suburban_schedule_revision(id),
 source_digest varchar(80) NOT NULL,
 accepted_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
-- Защита неизменности ниже слоя Java, включая прямой SQL.
CREATE OR REPLACE FUNCTION reject_suburban_schedule_mutation() RETURNS trigger
 LANGUAGE plpgsql SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
 RAISE EXCEPTION 'Опубликованное расписание неизменяемо' USING ERRCODE='23514';
END $$;
CREATE TRIGGER suburban_revision_immutable BEFORE UPDATE OR DELETE ON suburban_schedule_revision
 FOR EACH ROW EXECUTE FUNCTION reject_suburban_schedule_mutation();
CREATE TRIGGER suburban_stop_immutable BEFORE UPDATE OR DELETE ON suburban_schedule_stop
 FOR EACH ROW EXECUTE FUNCTION reject_suburban_schedule_mutation();
CREATE TRIGGER suburban_receipt_immutable BEFORE UPDATE OR DELETE ON suburban_schedule_receipt
 FOR EACH ROW EXECUTE FUNCTION reject_suburban_schedule_mutation();
