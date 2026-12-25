-- SOC-110: the cash book and bank book read the accounts marked as cash or bank. The chart's
-- operating bank account (code 1000) is a bank account; other accounts are marked when they are
-- added. Only asset accounts can be in a book.
ALTER TABLE ledger_account
    ADD COLUMN book TEXT CHECK (book IN ('CASH', 'BANK')),
    ADD CONSTRAINT ledger_account_book_is_an_asset CHECK (book IS NULL OR type = 'ASSET');

CREATE FUNCTION default_ledger_account_book() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF NEW.book IS NULL AND NEW.code = '1000' AND NEW.type = 'ASSET' THEN
        NEW.book := 'BANK';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ledger_account_default_book BEFORE INSERT ON ledger_account
    FOR EACH ROW EXECUTE FUNCTION default_ledger_account_book();

-- Backfill under the BYPASSRLS queue reader, as V11 and V23 do, so forced RLS stays on for the
-- runtime role; the grants are revoked below.
CREATE FUNCTION backfill_ledger_account_book() RETURNS void
LANGUAGE sql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    UPDATE public.ledger_account SET book = 'BANK' WHERE code = '1000' AND type = 'ASSET' AND book IS NULL;
$$;
REVOKE ALL ON FUNCTION backfill_ledger_account_book() FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT, UPDATE (book) ON ledger_account TO societix_outbox_queue_reader;
ALTER FUNCTION backfill_ledger_account_book() OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
DO $$ BEGIN
    EXECUTE format('GRANT EXECUTE ON FUNCTION backfill_ledger_account_book() TO %I', session_user);
END $$;
SELECT backfill_ledger_account_book();
DROP FUNCTION backfill_ledger_account_book();
REVOKE SELECT, UPDATE (book) ON ledger_account FROM societix_outbox_queue_reader;
REVOKE SELECT ON ledger_account FROM societix_outbox_queue_reader;

CREATE INDEX ix_ledger_entry_account_journal ON ledger_entry(tenant_id, account_id, txn_id);
CREATE INDEX ix_ledger_transaction_date ON ledger_transaction(tenant_id, txn_date);
