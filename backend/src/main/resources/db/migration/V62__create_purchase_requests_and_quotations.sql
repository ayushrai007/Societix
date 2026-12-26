-- SOC-115 part 1: purchase requests with lines and revisions, and vendor quotations with lines.
-- A request is edited as a draft; submission freezes its lines and every quotation in a revision
-- and opens a SOC-114 approval round (subject PURCHASE_REQUEST). A rejection returns the request to
-- draft as the next revision. Nothing here is ever deleted. Purchase orders and goods receipts are
-- part 2. See docs/api/procurement.md.
--
-- A request line keeps its id through every edit of the draft, and a quotation line prices a line by
-- that id, never by its position. Removing a line marks it removed instead of deleting it. When a
-- quoted line is removed, or its description, quantity or unit changes, every quotation pricing it
-- needs reconfirmation, and such a quotation neither counts nor can be submitted as the selection.

CREATE TABLE purchase_request (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    number INTEGER NOT NULL CHECK (number > 0),
    title VARCHAR(200) NOT NULL CHECK (length(btrim(title)) > 0),
    kind TEXT NOT NULL CHECK (kind IN ('SERVICE', 'GOODS', 'ASSET')),
    priority TEXT NOT NULL CHECK (priority IN ('LOW', 'NORMAL', 'HIGH', 'URGENT')),
    needed_by DATE,
    description VARCHAR(2000),
    -- The sum of the lines' estimates; a deferred trigger checks it at commit.
    estimated_minor BIGINT NOT NULL CHECK (estimated_minor >= 0),
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'SUBMITTED', 'APPROVED', 'CANCELLED')),
    revision INTEGER NOT NULL DEFAULT 1 CHECK (revision >= 1),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Moved by every quotation change, so the request's version covers its quotations.
    terms_changed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    cancelled_by UUID,
    cancelled_at TIMESTAMPTZ,
    cancel_reason VARCHAR(500),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, number),
    CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL AND cancelled_by IS NOT NULL
        AND cancel_reason IS NOT NULL AND length(btrim(cancel_reason)) > 0))
);
CREATE INDEX ix_purchase_request_status ON purchase_request (tenant_id, status, created_at);

CREATE TABLE purchase_request_line (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    request_id UUID NOT NULL,
    -- The line's position among the current lines; empty once the line is removed.
    line_no INTEGER CHECK (line_no BETWEEN 1 AND 100),
    description VARCHAR(500) NOT NULL CHECK (length(btrim(description)) > 0),
    qty NUMERIC(12, 3) NOT NULL CHECK (qty > 0),
    uom VARCHAR(20) NOT NULL CHECK (length(btrim(uom)) > 0),
    est_rate_minor BIGINT NOT NULL CHECK (est_rate_minor >= 0),
    est_amount_minor BIGINT GENERATED ALWAYS AS (round(qty * est_rate_minor)::bigint) STORED,
    hsn_sac VARCHAR(8) CHECK (hsn_sac ~ '^[0-9]{4,8}$'),
    removed_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    -- Checked at commit, so an edit can reorder the lines.
    UNIQUE (tenant_id, request_id, line_no) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (tenant_id, request_id) REFERENCES purchase_request (tenant_id, id),
    CHECK ((removed_at IS NULL) = (line_no IS NOT NULL))
);
CREATE INDEX ix_purchase_request_line_request ON purchase_request_line (tenant_id, request_id, line_no);

CREATE TABLE quotation (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    request_id UUID NOT NULL,
    vendor_id UUID NOT NULL,
    vendor_quote_ref VARCHAR(100),
    quote_date DATE NOT NULL,
    valid_until DATE CHECK (valid_until >= quote_date),
    payment_terms VARCHAR(500),
    delivery_terms VARCHAR(500),
    -- A SOC-52 file with purpose CONTRACT that this quotation owns.
    document_id UUID,
    -- Sums of the lines' taxable amounts and GST; a deferred trigger checks them at commit.
    amount_minor BIGINT NOT NULL CHECK (amount_minor >= 0),
    gst_minor BIGINT NOT NULL CHECK (gst_minor >= 0),
    total_minor BIGINT GENERATED ALWAYS AS (amount_minor + gst_minor) STORED,
    status TEXT NOT NULL DEFAULT 'RECEIVED' CHECK (status IN ('RECEIVED', 'SHORTLISTED', 'SELECTED', 'REJECTED')),
    -- Set when a request line this quotation prices is removed or changed; cleared by reconfirming
    -- the quotation or replacing its lines.
    needs_reconfirmation BOOLEAN NOT NULL DEFAULT false,
    recorded_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, request_id, vendor_id),
    FOREIGN KEY (tenant_id, request_id) REFERENCES purchase_request (tenant_id, id),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor (tenant_id, id),
    FOREIGN KEY (tenant_id, document_id) REFERENCES stored_file (tenant_id, id)
);
-- At most one selected quotation per request.
CREATE UNIQUE INDEX ux_quotation_selected ON quotation (tenant_id, request_id) WHERE status = 'SELECTED';
CREATE INDEX ix_quotation_request ON quotation (tenant_id, request_id, created_at, id);
CREATE INDEX ix_quotation_vendor ON quotation (tenant_id, vendor_id);

CREATE TABLE quotation_line (
    tenant_id UUID NOT NULL,
    quotation_id UUID NOT NULL,
    line_no INTEGER NOT NULL CHECK (line_no BETWEEN 1 AND 100),
    -- The request line this line prices, by its stable id, so lines compare across vendors and an
    -- edit of the request can never make it price another item.
    request_line_id UUID,
    description VARCHAR(500) NOT NULL CHECK (length(btrim(description)) > 0),
    hsn_sac VARCHAR(8) CHECK (hsn_sac ~ '^[0-9]{4,8}$'),
    qty NUMERIC(12, 3) NOT NULL CHECK (qty > 0),
    uom VARCHAR(20) NOT NULL CHECK (length(btrim(uom)) > 0),
    rate_minor BIGINT NOT NULL CHECK (rate_minor >= 0),
    discount_minor BIGINT NOT NULL DEFAULT 0 CHECK (discount_minor >= 0),
    taxable_minor BIGINT GENERATED ALWAYS AS (round(qty * rate_minor)::bigint - discount_minor) STORED,
    cgst_minor BIGINT NOT NULL DEFAULT 0 CHECK (cgst_minor >= 0),
    sgst_minor BIGINT NOT NULL DEFAULT 0 CHECK (sgst_minor >= 0),
    igst_minor BIGINT NOT NULL DEFAULT 0 CHECK (igst_minor >= 0),
    line_total_minor BIGINT GENERATED ALWAYS AS (
        round(qty * rate_minor)::bigint - discount_minor + cgst_minor + sgst_minor + igst_minor) STORED,
    PRIMARY KEY (tenant_id, quotation_id, line_no),
    FOREIGN KEY (tenant_id, quotation_id) REFERENCES quotation (tenant_id, id),
    FOREIGN KEY (tenant_id, request_line_id) REFERENCES purchase_request_line (tenant_id, id),
    CHECK (taxable_minor >= 0),
    -- Intra-state (CGST and SGST) or inter-state (IGST), never both.
    CHECK (igst_minor = 0 OR (cgst_minor = 0 AND sgst_minor = 0))
);
CREATE INDEX ix_quotation_line_request_line ON quotation_line (tenant_id, request_line_id);

-- One row per submission: the terms frozen at that moment, the round that approves them and how it
-- ended. Only the outcome columns change, once.
CREATE TABLE purchase_request_revision (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    request_id UUID NOT NULL,
    revision INTEGER NOT NULL CHECK (revision >= 1),
    terms JSONB NOT NULL,
    terms_digest CHAR(64) NOT NULL CHECK (terms_digest ~ '^[0-9a-f]{64}$'),
    amount_minor BIGINT NOT NULL CHECK (amount_minor >= 0),
    selected_quotation_id UUID NOT NULL,
    quotation_count INTEGER NOT NULL CHECK (quotation_count >= 1),
    min_quotations INTEGER NOT NULL CHECK (min_quotations BETWEEN 1 AND 10),
    min_quotations_setting_version BIGINT NOT NULL CHECK (min_quotations_setting_version >= 0),
    submitted_by UUID NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL,
    approval_round_id UUID NOT NULL,
    policy_id UUID NOT NULL,
    policy_version INTEGER NOT NULL CHECK (policy_version >= 1),
    outcome TEXT NOT NULL DEFAULT 'PENDING' CHECK (outcome IN ('PENDING', 'APPROVED', 'REJECTED', 'CANCELLED')),
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason VARCHAR(500),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, request_id, revision),
    FOREIGN KEY (tenant_id, request_id) REFERENCES purchase_request (tenant_id, id),
    FOREIGN KEY (tenant_id, selected_quotation_id) REFERENCES quotation (tenant_id, id),
    FOREIGN KEY (tenant_id, approval_round_id) REFERENCES approval_round (tenant_id, id),
    FOREIGN KEY (tenant_id, policy_id) REFERENCES approval_policy (tenant_id, id),
    CHECK (quotation_count >= min_quotations),
    CHECK ((outcome = 'PENDING') = (decided_at IS NULL)),
    CHECK ((outcome = 'REJECTED') <= (decision_reason IS NOT NULL AND decided_by IS NOT NULL))
);
-- At most one submission waits for approval per request.
CREATE UNIQUE INDEX ux_purchase_request_revision_pending ON purchase_request_revision (tenant_id, request_id)
    WHERE outcome = 'PENDING';

-- Guards ---------------------------------------------------------------------------------------------

-- A request's header changes only as a draft; status moves only along the documented edges; a
-- rejection is the only way back to draft and it raises the revision by one.
CREATE FUNCTION guard_purchase_request() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a purchase request is never deleted; cancel it' USING ERRCODE = '23514';
    END IF;
    IF (NEW.tenant_id, NEW.id, NEW.number, NEW.created_by, NEW.created_at)
            IS DISTINCT FROM (OLD.tenant_id, OLD.id, OLD.number, OLD.created_by, OLD.created_at) THEN
        RAISE EXCEPTION 'a purchase request keeps its identity' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'CANCELLED' THEN
        RAISE EXCEPTION 'a cancelled purchase request never changes' USING ERRCODE = '23514';
    END IF;
    IF (NEW.title, NEW.kind, NEW.priority, NEW.needed_by, NEW.description, NEW.estimated_minor, NEW.terms_changed_at)
            IS DISTINCT FROM
       (OLD.title, OLD.kind, OLD.priority, OLD.needed_by, OLD.description, OLD.estimated_minor, OLD.terms_changed_at)
       AND NOT (OLD.status = 'DRAFT' AND NEW.status = 'DRAFT') THEN
        RAISE EXCEPTION 'a purchase request''s terms change only while it is a draft' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> NEW.status AND NOT (
            (OLD.status = 'DRAFT' AND NEW.status IN ('SUBMITTED', 'CANCELLED'))
            OR (OLD.status = 'SUBMITTED' AND NEW.status IN ('APPROVED', 'DRAFT', 'CANCELLED'))
            OR (OLD.status = 'APPROVED' AND NEW.status = 'CANCELLED')) THEN
        RAISE EXCEPTION 'invalid purchase request status change' USING ERRCODE = '23514';
    END IF;
    IF NEW.revision IS DISTINCT FROM (CASE WHEN OLD.status = 'SUBMITTED' AND NEW.status = 'DRAFT'
            THEN OLD.revision + 1 ELSE OLD.revision END) THEN
        RAISE EXCEPTION 'a purchase request''s revision rises by one only when a rejection returns it to draft'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'SUBMITTED' AND OLD.status = 'DRAFT' AND NOT EXISTS (
            SELECT 1 FROM purchase_request_revision revision
            WHERE revision.tenant_id = NEW.tenant_id AND revision.request_id = NEW.id
              AND revision.revision = NEW.revision AND revision.outcome = 'PENDING') THEN
        RAISE EXCEPTION 'a submission needs its frozen revision' USING ERRCODE = '23514';
    END IF;
    -- The selected quotation must price only current lines of this request, and must not be waiting
    -- for reconfirmation after an edit of the lines it prices.
    IF NEW.status = 'SUBMITTED' AND OLD.status = 'DRAFT' AND EXISTS (
            SELECT 1 FROM quotation selected
            WHERE selected.tenant_id = NEW.tenant_id AND selected.request_id = NEW.id
              AND selected.status = 'SELECTED'
              AND (selected.needs_reconfirmation OR EXISTS (
                    SELECT 1 FROM quotation_line line
                    LEFT JOIN purchase_request_line priced
                        ON priced.tenant_id = line.tenant_id AND priced.id = line.request_line_id
                    WHERE line.tenant_id = selected.tenant_id AND line.quotation_id = selected.id
                      AND line.request_line_id IS NOT NULL
                      AND (priced.id IS NULL OR priced.request_id <> NEW.id OR priced.removed_at IS NOT NULL)))) THEN
        RAISE EXCEPTION 'the selected quotation must price current lines of the request and be reconfirmed'
            USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_request_guard BEFORE UPDATE OR DELETE ON purchase_request
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_request();

-- Lines, quotations and quotation lines change only while their request is a draft.
CREATE FUNCTION guard_purchase_request_terms() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    row_tenant UUID;
    target_request UUID;
    request_status TEXT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        row_tenant := OLD.tenant_id;
    ELSE
        row_tenant := NEW.tenant_id;
    END IF;
    IF TG_TABLE_NAME = 'quotation' AND TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a quotation is never deleted; reject it' USING ERRCODE = '23514';
    END IF;
    IF TG_TABLE_NAME = 'purchase_request_line' AND TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a purchase request line is never deleted; remove it' USING ERRCODE = '23514';
    END IF;
    IF TG_TABLE_NAME = 'purchase_request_line' THEN
        target_request := NEW.request_id;
        IF TG_OP = 'INSERT' AND NEW.removed_at IS NOT NULL THEN
            RAISE EXCEPTION 'a purchase request line starts current' USING ERRCODE = '23514';
        END IF;
        IF TG_OP = 'UPDATE' AND (NEW.tenant_id, NEW.id, NEW.request_id) IS DISTINCT FROM
                (OLD.tenant_id, OLD.id, OLD.request_id) THEN
            RAISE EXCEPTION 'a purchase request line keeps its identity' USING ERRCODE = '23514';
        END IF;
        IF TG_OP = 'UPDATE' AND OLD.removed_at IS NOT NULL THEN
            RAISE EXCEPTION 'a removed purchase request line never changes' USING ERRCODE = '23514';
        END IF;
    ELSIF TG_TABLE_NAME = 'quotation' THEN
        target_request := NEW.request_id;
        IF TG_OP = 'UPDATE' AND (NEW.tenant_id, NEW.id, NEW.request_id, NEW.vendor_id, NEW.recorded_by, NEW.created_at)
                IS DISTINCT FROM (OLD.tenant_id, OLD.id, OLD.request_id, OLD.vendor_id, OLD.recorded_by, OLD.created_at)
                THEN
            RAISE EXCEPTION 'a quotation keeps its request and vendor' USING ERRCODE = '23514';
        END IF;
    ELSE
        SELECT quotation.request_id INTO target_request FROM quotation
        WHERE quotation.tenant_id = row_tenant
          AND quotation.id = CASE WHEN TG_OP = 'DELETE' THEN OLD.quotation_id ELSE NEW.quotation_id END;
        -- A quoted line prices a current line of its own quotation's request.
        IF TG_OP <> 'DELETE' AND NEW.request_line_id IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM purchase_request_line priced
                WHERE priced.tenant_id = row_tenant AND priced.id = NEW.request_line_id
                  AND priced.request_id = target_request AND priced.removed_at IS NULL) THEN
            RAISE EXCEPTION 'a quotation line prices a current line of its own request' USING ERRCODE = '23514';
        END IF;
    END IF;
    SELECT request.status INTO request_status FROM purchase_request request
    WHERE request.tenant_id = row_tenant AND request.id = target_request;
    IF request_status IS DISTINCT FROM 'DRAFT' THEN
        RAISE EXCEPTION 'a purchase request''s lines and quotations change only while it is a draft'
            USING ERRCODE = '23514';
    END IF;
    IF TG_TABLE_NAME = 'quotation' AND TG_OP = 'UPDATE' THEN
        NEW.version := OLD.version + 1;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_request_line_guard BEFORE INSERT OR UPDATE OR DELETE ON purchase_request_line
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_request_terms();
CREATE TRIGGER quotation_guard BEFORE INSERT OR UPDATE OR DELETE ON quotation
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_request_terms();
CREATE TRIGGER quotation_line_guard BEFORE INSERT OR UPDATE OR DELETE ON quotation_line
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_request_terms();

-- Removing a request line, or changing what it asks for (description, quantity or unit), marks every
-- quotation pricing it as needing reconfirmation. A move to another position or a new estimate does not.
CREATE FUNCTION flag_quotations_of_changed_line() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF NEW.removed_at IS DISTINCT FROM OLD.removed_at
            OR (NEW.description, NEW.qty, NEW.uom) IS DISTINCT FROM (OLD.description, OLD.qty, OLD.uom) THEN
        UPDATE quotation SET needs_reconfirmation = true
        WHERE quotation.tenant_id = NEW.tenant_id AND quotation.request_id = NEW.request_id
          AND NOT quotation.needs_reconfirmation
          AND EXISTS (SELECT 1 FROM quotation_line line
                      WHERE line.tenant_id = quotation.tenant_id AND line.quotation_id = quotation.id
                        AND line.request_line_id = NEW.id);
    END IF;
    RETURN NULL;
END $$;
CREATE TRIGGER purchase_request_line_flags_quotations AFTER UPDATE ON purchase_request_line
    FOR EACH ROW EXECUTE FUNCTION flag_quotations_of_changed_line();

-- At commit, a request's estimate is the sum of its current lines, and a quotation's amounts are the
-- sums of its lines. Each has at least one line.
CREATE FUNCTION check_purchase_request_totals() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    row_tenant UUID;
    target UUID;
    line_count INTEGER;
    line_amount BIGINT;
    line_gst BIGINT;
    header_amount BIGINT;
    header_gst BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        row_tenant := OLD.tenant_id;
    ELSE
        row_tenant := NEW.tenant_id;
    END IF;
    IF TG_TABLE_NAME IN ('purchase_request', 'purchase_request_line') THEN
        IF TG_TABLE_NAME = 'purchase_request' THEN
            target := NEW.id;
        ELSIF TG_OP = 'DELETE' THEN
            target := OLD.request_id;
        ELSE
            target := NEW.request_id;
        END IF;
        SELECT request.estimated_minor INTO header_amount FROM purchase_request request
        WHERE request.tenant_id = row_tenant AND request.id = target;
        SELECT count(*), COALESCE(sum(line.est_amount_minor), 0) INTO line_count, line_amount
        FROM purchase_request_line line
        WHERE line.tenant_id = row_tenant AND line.request_id = target AND line.removed_at IS NULL;
        IF line_count = 0 OR header_amount IS DISTINCT FROM line_amount THEN
            RAISE EXCEPTION 'a purchase request needs lines whose estimates add up to its estimate'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        IF TG_TABLE_NAME = 'quotation' THEN
            target := NEW.id;
        ELSIF TG_OP = 'DELETE' THEN
            target := OLD.quotation_id;
        ELSE
            target := NEW.quotation_id;
        END IF;
        SELECT quotation.amount_minor, quotation.gst_minor INTO header_amount, header_gst FROM quotation
        WHERE quotation.tenant_id = row_tenant AND quotation.id = target;
        SELECT count(*), COALESCE(sum(line.taxable_minor), 0),
               COALESCE(sum(line.cgst_minor + line.sgst_minor + line.igst_minor), 0)
        INTO line_count, line_amount, line_gst
        FROM quotation_line line WHERE line.tenant_id = row_tenant AND line.quotation_id = target;
        IF line_count = 0 OR header_amount IS DISTINCT FROM line_amount OR header_gst IS DISTINCT FROM line_gst THEN
            RAISE EXCEPTION 'a quotation needs lines whose amounts add up to its amount and GST'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER purchase_request_totals AFTER INSERT OR UPDATE ON purchase_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_purchase_request_totals();
CREATE CONSTRAINT TRIGGER purchase_request_line_totals AFTER INSERT OR UPDATE ON purchase_request_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_purchase_request_totals();
CREATE CONSTRAINT TRIGGER quotation_totals AFTER INSERT OR UPDATE ON quotation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_purchase_request_totals();
CREATE CONSTRAINT TRIGGER quotation_line_totals AFTER INSERT OR UPDATE OR DELETE ON quotation_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_purchase_request_totals();

-- A revision's frozen terms never change; its outcome is set once.
CREATE FUNCTION guard_purchase_request_revision() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a purchase request revision is never deleted' USING ERRCODE = '23514';
    END IF;
    IF (NEW.tenant_id, NEW.id, NEW.request_id, NEW.revision, NEW.terms, NEW.terms_digest, NEW.amount_minor,
            NEW.selected_quotation_id, NEW.quotation_count, NEW.min_quotations, NEW.min_quotations_setting_version,
            NEW.submitted_by, NEW.submitted_at, NEW.approval_round_id, NEW.policy_id, NEW.policy_version)
       IS DISTINCT FROM
       (OLD.tenant_id, OLD.id, OLD.request_id, OLD.revision, OLD.terms, OLD.terms_digest, OLD.amount_minor,
            OLD.selected_quotation_id, OLD.quotation_count, OLD.min_quotations, OLD.min_quotations_setting_version,
            OLD.submitted_by, OLD.submitted_at, OLD.approval_round_id, OLD.policy_id, OLD.policy_version) THEN
        RAISE EXCEPTION 'a purchase request revision''s frozen terms never change' USING ERRCODE = '23514';
    END IF;
    IF OLD.outcome <> 'PENDING' THEN
        RAISE EXCEPTION 'a purchase request revision''s outcome is set once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_request_revision_guard BEFORE UPDATE OR DELETE ON purchase_request_revision
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_request_revision();

-- Audit -----------------------------------------------------------------------------------------------

-- Extend the audit allowlist without removing actions introduced by earlier migrations.
DO $$
DECLARE existing_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN (%L, %L, %L, %L))',
        existing_check, 'PURCHASE_REQUEST_SUBMITTED', 'PURCHASE_REQUEST_APPROVED', 'PURCHASE_REQUEST_RETURNED',
        'PURCHASE_REQUEST_CANCELLED');
END $$;

-- Every status change goes to the audit chain in the same transaction. A submission, its approval and
-- its return to draft use the revision's id as the operation id; a cancellation uses the request's.
CREATE FUNCTION audit_purchase_request() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    action_name TEXT;
    operation UUID;
BEGIN
    IF OLD.status IS NOT DISTINCT FROM NEW.status THEN
        RETURN NEW;
    END IF;
    IF NEW.status = 'CANCELLED' THEN
        action_name := 'PURCHASE_REQUEST_CANCELLED';
        operation := NEW.id;
    ELSE
        action_name := CASE NEW.status
            WHEN 'SUBMITTED' THEN 'PURCHASE_REQUEST_SUBMITTED'
            WHEN 'APPROVED' THEN 'PURCHASE_REQUEST_APPROVED'
            ELSE 'PURCHASE_REQUEST_RETURNED' END;
        SELECT revision.id INTO STRICT operation FROM public.purchase_request_revision revision
        WHERE revision.tenant_id = NEW.tenant_id AND revision.request_id = NEW.id
          AND revision.revision = OLD.revision;
    END IF;
    INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
    VALUES (NEW.tenant_id, action_name, operation, 'purchase_request', NEW.id);
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_request_audit AFTER UPDATE OF status ON purchase_request
    FOR EACH ROW EXECUTE FUNCTION audit_purchase_request();

-- Row-level security and grants ---------------------------------------------------------------------

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['purchase_request', 'purchase_request_line', 'quotation', 'quotation_line',
            'purchase_request_revision'] LOOP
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

GRANT SELECT, INSERT ON purchase_request, purchase_request_line, quotation, quotation_line,
    purchase_request_revision TO "${app_runtime_role}";
GRANT UPDATE (title, kind, priority, needed_by, description, estimated_minor, status, revision, terms_changed_at,
    cancelled_by, cancelled_at, cancel_reason, version) ON purchase_request TO "${app_runtime_role}";
GRANT UPDATE (line_no, description, qty, uom, est_rate_minor, hsn_sac, removed_at) ON purchase_request_line
    TO "${app_runtime_role}";
GRANT DELETE ON quotation_line TO "${app_runtime_role}";
GRANT UPDATE (vendor_quote_ref, quote_date, valid_until, payment_terms, delivery_terms, document_id, amount_minor,
    gst_minor, status, needs_reconfirmation, version) ON quotation TO "${app_runtime_role}";
GRANT UPDATE (outcome, decided_by, decided_at, decision_reason) ON purchase_request_revision TO "${app_runtime_role}";
