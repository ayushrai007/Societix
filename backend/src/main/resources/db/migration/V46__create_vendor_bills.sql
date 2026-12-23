-- SOC-113: vendor bills and payment against bills. A treasurer records a vendor's invoice as a bill;
-- a different user approves it, which accrues expense, input tax, TDS payable and vendor payable in
-- one journal. A payout can then settle one or more approved bills: its journal moves the money out
-- of vendor payable instead of booking the expense again. Bill status follows the executed payouts.

-- Vendors payable, next to the payout accounts of V12.
CREATE OR REPLACE FUNCTION seed_payout_accounts(society_id UUID) RETURNS void
LANGUAGE sql SET search_path = public, pg_temp AS $$
    INSERT INTO ledger_account(tenant_id, code, name, type, normal_side, is_fund)
    SELECT society_id, code, name, type, normal_side, FALSE FROM (VALUES
        ('1000', 'Bank - Operating', 'ASSET', 'D'),
        ('1300', 'GST Input Tax Credit', 'ASSET', 'D'),
        ('2000', 'Vendors Payable', 'LIABILITY', 'C'),
        ('2100', 'TDS Payable', 'LIABILITY', 'C'),
        ('5000', 'Vendor Expense', 'EXPENSE', 'D')
    ) AS accounts(code, name, type, normal_side)
    ON CONFLICT (tenant_id, code) DO NOTHING;
$$;

CREATE FUNCTION backfill_vendor_payable_account() RETURNS void
LANGUAGE sql
SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    INSERT INTO public.ledger_account(tenant_id, code, name, type, normal_side, is_fund)
    SELECT society.id, '2000', 'Vendors Payable', 'LIABILITY', 'C', FALSE FROM public.society
    ON CONFLICT (tenant_id, code) DO NOTHING;
$$;
REVOKE ALL ON FUNCTION backfill_vendor_payable_account() FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO societix_outbox_queue_reader;
GRANT SELECT, INSERT ON ledger_account TO societix_outbox_queue_reader;
GRANT USAGE ON SEQUENCE ledger_account_id_seq TO societix_outbox_queue_reader;
ALTER FUNCTION backfill_vendor_payable_account() OWNER TO societix_outbox_queue_reader;
REVOKE CREATE ON SCHEMA public FROM societix_outbox_queue_reader;
DO $$ BEGIN
    EXECUTE format('GRANT EXECUTE ON FUNCTION backfill_vendor_payable_account() TO %I', session_user);
END $$;
SELECT backfill_vendor_payable_account();
DROP FUNCTION backfill_vendor_payable_account();
REVOKE SELECT, INSERT ON ledger_account FROM societix_outbox_queue_reader;
REVOKE USAGE ON SEQUENCE ledger_account_id_seq FROM societix_outbox_queue_reader;

CREATE TABLE vendor_bill (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    vendor_id UUID NOT NULL,
    vendor_invoice_no VARCHAR(100) NOT NULL CHECK (length(btrim(vendor_invoice_no)) > 0),
    bill_date DATE NOT NULL,
    due_on DATE NOT NULL CHECK (due_on >= bill_date),
    -- A SOC-115 purchase order, once that table exists.
    po_id UUID,
    gross_minor BIGINT NOT NULL CHECK (gross_minor > 0),
    gst_input_minor BIGINT NOT NULL DEFAULT 0 CHECK (gst_input_minor >= 0),
    tds_section VARCHAR(10) CHECK (tds_section ~ '^[0-9]{3}[A-Z]{0,3}$'),
    tds_minor BIGINT NOT NULL DEFAULT 0 CHECK (tds_minor >= 0),
    payable_minor BIGINT GENERATED ALWAYS AS (gross_minor + gst_input_minor - tds_minor) STORED,
    -- The expense head (5000 unless the treasurer names another) and the vendor's payable account
    -- (the vendor master's, or 2000), fixed when the bill is recorded.
    expense_account_id BIGINT NOT NULL,
    payable_account_id BIGINT NOT NULL,
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'APPROVED', 'PART_PAID', 'PAID', 'CANCELLED')),
    description VARCHAR(500),
    maker_id UUID NOT NULL,
    checker_id UUID,
    approved_at TIMESTAMPTZ,
    txn_id UUID,
    cancelled_by UUID,
    cancelled_at TIMESTAMPTZ,
    cancel_reason VARCHAR(500),
    reversal_txn_id UUID,
    idempotency_key VARCHAR(200) NOT NULL CHECK (length(btrim(idempotency_key)) > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, vendor_id, vendor_invoice_no),
    UNIQUE (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor(tenant_id, id),
    FOREIGN KEY (tenant_id, expense_account_id) REFERENCES ledger_account(tenant_id, id),
    FOREIGN KEY (tenant_id, payable_account_id) REFERENCES ledger_account(tenant_id, id),
    FOREIGN KEY (tenant_id, txn_id) REFERENCES ledger_transaction(tenant_id, id),
    FOREIGN KEY (tenant_id, reversal_txn_id) REFERENCES ledger_transaction(tenant_id, id),
    CHECK (payable_minor > 0),
    CHECK ((tds_minor > 0) <= (tds_section IS NOT NULL)),
    CHECK (checker_id IS NULL OR checker_id <> maker_id),
    -- Approval accrues the bill; a cancelled approved bill is reversed.
    CHECK ((status IN ('APPROVED', 'PART_PAID', 'PAID')) <= (checker_id IS NOT NULL AND approved_at IS NOT NULL
        AND txn_id IS NOT NULL)),
    CHECK ((status = 'DRAFT') <= (checker_id IS NULL AND txn_id IS NULL)),
    CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL AND cancel_reason IS NOT NULL)),
    CHECK ((reversal_txn_id IS NOT NULL) = (status = 'CANCELLED' AND txn_id IS NOT NULL))
);
CREATE INDEX ix_vendor_bill_vendor ON vendor_bill(tenant_id, vendor_id, status, due_on);

-- A payout settles bills: each row is part of the payout paid against one bill.
CREATE TABLE payout_allocation (
    tenant_id UUID NOT NULL,
    payout_id UUID NOT NULL,
    bill_id UUID NOT NULL,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    PRIMARY KEY (tenant_id, payout_id, bill_id),
    FOREIGN KEY (tenant_id, payout_id) REFERENCES vendor_payout(tenant_id, id),
    FOREIGN KEY (tenant_id, bill_id) REFERENCES vendor_bill(tenant_id, id)
);
CREATE INDEX ix_payout_allocation_bill ON payout_allocation(tenant_id, bill_id);

-- Only these changes are allowed after insert: approval, cancellation, and the paid status.
CREATE FUNCTION guard_vendor_bill() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a vendor bill is never deleted; cancel it' USING ERRCODE = '23514';
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.vendor_id, NEW.vendor_invoice_no, NEW.bill_date, NEW.due_on, NEW.po_id,
            NEW.gross_minor, NEW.gst_input_minor, NEW.tds_section, NEW.tds_minor, NEW.expense_account_id,
            NEW.payable_account_id, NEW.maker_id,
            NEW.idempotency_key, NEW.created_at, NEW.description)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.vendor_id, OLD.vendor_invoice_no, OLD.bill_date, OLD.due_on, OLD.po_id,
            OLD.gross_minor, OLD.gst_input_minor, OLD.tds_section, OLD.tds_minor, OLD.expense_account_id,
            OLD.payable_account_id, OLD.maker_id,
            OLD.idempotency_key, OLD.created_at, OLD.description) THEN
        RAISE EXCEPTION 'a vendor bill''s details cannot change; cancel it and record it again' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'CANCELLED' OR (OLD.status <> NEW.status AND NOT (
            (OLD.status = 'DRAFT' AND NEW.status IN ('APPROVED', 'CANCELLED'))
            OR (OLD.status IN ('APPROVED', 'PART_PAID', 'PAID') AND NEW.status IN ('APPROVED', 'PART_PAID', 'PAID'))
            OR (OLD.status = 'APPROVED' AND NEW.status = 'CANCELLED'))) THEN
        RAISE EXCEPTION 'invalid vendor bill status change' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'DRAFT' AND (NEW.checker_id, NEW.approved_at, NEW.txn_id)
            IS DISTINCT FROM (OLD.checker_id, OLD.approved_at, OLD.txn_id) THEN
        RAISE EXCEPTION 'an approved bill keeps its approval and journal' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'CANCELLED' AND EXISTS (
            SELECT 1 FROM payout_allocation allocation
            JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id AND payout.id = allocation.payout_id
            WHERE allocation.tenant_id = NEW.tenant_id AND allocation.bill_id = NEW.id
              AND payout.status IN ('REQUESTED', 'APPROVED', 'SUBMITTED', 'EXECUTED')) THEN
        RAISE EXCEPTION 'a bill with a payout against it cannot be cancelled' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER vendor_bill_guard BEFORE UPDATE OR DELETE ON vendor_bill
    FOR EACH ROW EXECUTE FUNCTION guard_vendor_bill();

-- Allocations are written with their payout and never change.
CREATE FUNCTION guard_payout_allocation() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    payable BIGINT;
    committed BIGINT;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'payout allocations cannot change' USING ERRCODE = '23514';
    END IF;
    SELECT bill.payable_minor INTO payable FROM vendor_bill bill
    JOIN vendor_payout payout ON payout.tenant_id = bill.tenant_id AND payout.vendor_id = bill.vendor_id
    WHERE bill.tenant_id = NEW.tenant_id AND bill.id = NEW.bill_id AND bill.status IN ('APPROVED', 'PART_PAID')
      AND payout.id = NEW.payout_id AND payout.status = 'REQUESTED'
    FOR UPDATE OF bill;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'an allocation needs a requested payout and an approved bill of the same vendor'
            USING ERRCODE = '23514';
    END IF;
    -- Money already paid, or on its way, counts against the bill; a closed payout frees its share.
    SELECT COALESCE(SUM(allocation.amount_minor), 0) INTO committed FROM payout_allocation allocation
    JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id AND payout.id = allocation.payout_id
    WHERE allocation.tenant_id = NEW.tenant_id AND allocation.bill_id = NEW.bill_id
      AND payout.status IN ('REQUESTED', 'APPROVED', 'SUBMITTED', 'EXECUTED');
    IF committed + NEW.amount_minor > payable THEN
        RAISE EXCEPTION 'the allocation is more than the bill still owes' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER payout_allocation_guard BEFORE INSERT OR UPDATE OR DELETE ON payout_allocation
    FOR EACH ROW EXECUTE FUNCTION guard_payout_allocation();

-- A bill's paid status follows the executed payouts against it. A failure or return after
-- execution takes the payment back off the bill.
CREATE FUNCTION refresh_vendor_bill_paid_status() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF OLD.status IS NOT DISTINCT FROM NEW.status THEN
        RETURN NEW;
    END IF;
    UPDATE vendor_bill bill SET status = CASE
            WHEN paid.amount >= bill.payable_minor THEN 'PAID'
            WHEN paid.amount > 0 THEN 'PART_PAID'
            ELSE 'APPROVED' END
    FROM (SELECT allocation.bill_id,
                 COALESCE(SUM(allocation.amount_minor) FILTER (WHERE payout.status = 'EXECUTED'), 0) AS amount
          FROM payout_allocation allocation
          JOIN vendor_payout payout ON payout.tenant_id = allocation.tenant_id AND payout.id = allocation.payout_id
          WHERE allocation.tenant_id = NEW.tenant_id
            AND allocation.bill_id IN (SELECT bill_id FROM payout_allocation
                                       WHERE tenant_id = NEW.tenant_id AND payout_id = NEW.id)
          GROUP BY allocation.bill_id) paid
    WHERE bill.tenant_id = NEW.tenant_id AND bill.id = paid.bill_id AND bill.status IN ('APPROVED', 'PART_PAID', 'PAID')
      AND bill.status <> CASE
            WHEN paid.amount >= bill.payable_minor THEN 'PAID'
            WHEN paid.amount > 0 THEN 'PART_PAID'
            ELSE 'APPROVED' END;
    RETURN NEW;
END $$;
CREATE TRIGGER vendor_payout_bill_status AFTER UPDATE OF status ON vendor_payout
    FOR EACH ROW EXECUTE FUNCTION refresh_vendor_bill_paid_status();

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['vendor_bill', 'payout_allocation'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', table_name);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', table_name);
        EXECUTE format($policy$CREATE POLICY tenant_isolation ON %I USING (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        ) WITH CHECK (
            tenant_id = CASE
                WHEN current_setting('app.tenant_id', true) ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                THEN current_setting('app.tenant_id', true)::uuid ELSE NULL::uuid END
        )$policy$, table_name);
    END LOOP;
END $$;
GRANT SELECT, INSERT ON vendor_bill, payout_allocation TO "${app_runtime_role}";
GRANT UPDATE (status, checker_id, approved_at, txn_id, cancelled_by, cancelled_at, cancel_reason, reversal_txn_id,
    version) ON vendor_bill TO "${app_runtime_role}";
