-- SOC-109: manual vouchers. A treasurer drafts a voucher (journal, payment, receipt or contra) with
-- balanced lines; a different committee member approves it, which posts one ledger journal under the
-- SOC-100 period rules and gives it the next number in its type's series for that financial year. A
-- voucher is never deleted: a draft can be rejected, and a posted voucher is corrected by a reversing
-- voucher that goes through the same approval.

ALTER TABLE ledger_transaction
    ADD COLUMN voucher_type TEXT CHECK (voucher_type IN ('JOURNAL', 'PAYMENT', 'RECEIPT', 'CONTRA')),
    ADD COLUMN voucher_financial_year DATE,
    ADD COLUMN voucher_number TEXT CHECK (voucher_number IS NULL OR length(btrim(voucher_number)) > 0),
    ADD CONSTRAINT ledger_transaction_voucher_fields CHECK (
        (voucher_type IS NULL) = (voucher_number IS NULL)
        AND (voucher_type IS NULL) = (voucher_financial_year IS NULL)),
    ADD CONSTRAINT ledger_transaction_voucher_number_unique
        UNIQUE (tenant_id, voucher_type, voucher_financial_year, voucher_number);

-- A numbered journal belongs to the financial year of its posting date.
CREATE FUNCTION check_ledger_voucher_financial_year() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF NEW.voucher_type IS NOT NULL
            AND NEW.voucher_financial_year IS DISTINCT FROM accounting_financial_year_start(NEW.txn_date) THEN
        RAISE EXCEPTION 'a voucher number belongs to the financial year of the posting date' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ledger_transaction_voucher_financial_year BEFORE INSERT ON ledger_transaction
    FOR EACH ROW EXECUTE FUNCTION check_ledger_voucher_financial_year();

-- The last number given in each series. Approval takes the next one under the row lock, so numbers
-- run without gaps or repeats per society, voucher type and financial year.
CREATE TABLE ledger_voucher_series (
    tenant_id UUID NOT NULL REFERENCES society(id),
    voucher_type TEXT NOT NULL CHECK (voucher_type IN ('JOURNAL', 'PAYMENT', 'RECEIPT', 'CONTRA')),
    financial_year_start DATE NOT NULL CHECK (financial_year_start = accounting_financial_year_start(financial_year_start)),
    last_number INTEGER NOT NULL CHECK (last_number > 0),
    PRIMARY KEY (tenant_id, voucher_type, financial_year_start)
);

CREATE TABLE ledger_voucher (
    id UUID PRIMARY KEY,
    tenant_id UUID NOT NULL REFERENCES society(id),
    voucher_type TEXT NOT NULL CHECK (voucher_type IN ('JOURNAL', 'PAYMENT', 'RECEIPT', 'CONTRA')),
    voucher_date DATE NOT NULL,
    narration VARCHAR(500) NOT NULL CHECK (length(btrim(narration)) > 0),
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'POSTED', 'REJECTED')),
    maker_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    reverses_voucher_id UUID,
    checker_id UUID,
    decided_at TIMESTAMPTZ,
    rejection_reason VARCHAR(500),
    ledger_transaction_id UUID,
    financial_year_start DATE,
    voucher_number TEXT,
    -- Set by the insert trigger; lines may be written only in this transaction.
    created_in_xact XID8,
    UNIQUE (tenant_id, id),
    UNIQUE (tenant_id, ledger_transaction_id),
    FOREIGN KEY (tenant_id, reverses_voucher_id) REFERENCES ledger_voucher(tenant_id, id),
    FOREIGN KEY (tenant_id, ledger_transaction_id) REFERENCES ledger_transaction(tenant_id, id),
    CHECK (reverses_voucher_id IS DISTINCT FROM id),
    CHECK (checker_id IS NULL OR checker_id <> maker_id OR status = 'REJECTED'),
    CHECK ((status = 'DRAFT') = (checker_id IS NULL AND decided_at IS NULL)),
    CHECK ((status = 'POSTED') = (ledger_transaction_id IS NOT NULL)),
    CHECK ((status = 'POSTED') = (voucher_number IS NOT NULL AND financial_year_start IS NOT NULL)),
    CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL AND length(btrim(rejection_reason)) > 0))
);
-- A posted voucher is reversed at most once: one reversal that is a draft or posted. A rejected
-- reversal draft stays in the history and frees the voucher for a corrected one.
CREATE UNIQUE INDEX ux_ledger_voucher_live_reversal ON ledger_voucher(tenant_id, reverses_voucher_id)
    WHERE reverses_voucher_id IS NOT NULL AND status <> 'REJECTED';
CREATE INDEX ix_ledger_voucher_listing ON ledger_voucher(tenant_id, created_at DESC, id);

CREATE TABLE ledger_voucher_line (
    tenant_id UUID NOT NULL,
    voucher_id UUID NOT NULL,
    line_number SMALLINT NOT NULL CHECK (line_number > 0),
    account_id BIGINT NOT NULL,
    debit_minor BIGINT NOT NULL CHECK (debit_minor >= 0),
    credit_minor BIGINT NOT NULL CHECK (credit_minor >= 0),
    memo VARCHAR(200),
    PRIMARY KEY (tenant_id, voucher_id, line_number),
    CHECK ((debit_minor = 0) <> (credit_minor = 0)),
    FOREIGN KEY (tenant_id, voucher_id) REFERENCES ledger_voucher(tenant_id, id),
    FOREIGN KEY (tenant_id, account_id) REFERENCES ledger_account(tenant_id, id)
);

-- A voucher moves only DRAFT -> POSTED or DRAFT -> REJECTED, and then never changes.
CREATE FUNCTION guard_ledger_voucher() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'DRAFT' THEN
            RAISE EXCEPTION 'a voucher starts as a draft' USING ERRCODE = '23514';
        END IF;
        NEW.created_in_xact := pg_current_xact_id();
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a voucher is never deleted; reject a draft or reverse a posted voucher'
            USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'DRAFT' OR NEW.status = 'DRAFT' THEN
        RAISE EXCEPTION 'only a draft voucher can be posted or rejected, once' USING ERRCODE = '23514';
    END IF;
    IF (NEW.id, NEW.tenant_id, NEW.voucher_type, NEW.voucher_date, NEW.narration, NEW.maker_id,
            NEW.created_at, NEW.reverses_voucher_id, NEW.created_in_xact)
       IS DISTINCT FROM
       (OLD.id, OLD.tenant_id, OLD.voucher_type, OLD.voucher_date, OLD.narration, OLD.maker_id,
            OLD.created_at, OLD.reverses_voucher_id, OLD.created_in_xact) THEN
        RAISE EXCEPTION 'a voucher''s details cannot change' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ledger_voucher_guard BEFORE INSERT OR UPDATE OR DELETE ON ledger_voucher
    FOR EACH ROW EXECUTE FUNCTION guard_ledger_voucher();

-- Lines are written with their draft, in the same transaction, and never change afterwards.
CREATE FUNCTION guard_ledger_voucher_line() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'voucher lines cannot change' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM ledger_voucher
                   WHERE tenant_id = NEW.tenant_id AND id = NEW.voucher_id AND status = 'DRAFT'
                     AND created_in_xact = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'voucher lines are written only with their draft' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER ledger_voucher_line_guard BEFORE INSERT OR UPDATE OR DELETE ON ledger_voucher_line
    FOR EACH ROW EXECUTE FUNCTION guard_ledger_voucher_line();

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['ledger_voucher_series', 'ledger_voucher', 'ledger_voucher_line'] LOOP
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

GRANT SELECT, INSERT, UPDATE (last_number) ON ledger_voucher_series TO "${app_runtime_role}";
GRANT SELECT, INSERT ON ledger_voucher, ledger_voucher_line TO "${app_runtime_role}";
GRANT UPDATE (status, checker_id, decided_at, rejection_reason, ledger_transaction_id, financial_year_start,
    voucher_number) ON ledger_voucher TO "${app_runtime_role}";
