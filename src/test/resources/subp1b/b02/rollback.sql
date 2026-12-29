-- Только synthetic тест: искусственный сбой ПОСЛЕ insert revision/stop, ДО commit receipt.
CREATE OR REPLACE FUNCTION subp1b_b02_abort_receipt() RETURNS trigger LANGUAGE plpgsql
 SET search_path = pg_catalog, public, pg_temp AS $$
BEGIN
 IF EXISTS (SELECT 1 FROM suburban_schedule_revision r WHERE r.id=NEW.revision_id
            AND r.schedule_key='rollback-only') THEN
   RAISE EXCEPTION 'B-02 synthetic rollback fixture' USING ERRCODE='23514';
 END IF;
 RETURN NEW;
END $$;
CREATE TRIGGER subp1b_b02_receipt_abort BEFORE INSERT ON suburban_schedule_receipt
 FOR EACH ROW EXECUTE FUNCTION subp1b_b02_abort_receipt();
