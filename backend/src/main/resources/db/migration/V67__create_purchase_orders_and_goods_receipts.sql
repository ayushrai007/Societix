-- SOC-115 part 2: purchase orders with lines and revisions, and goods receipts against order lines.
-- An order is made from an approved purchase request's selected quotation, or standalone, and is
-- edited as a draft. Submission freezes its terms in a revision and opens a SOC-114 approval round
-- (subject PURCHASE_ORDER); the last approval issues it. An amendment returns an issued order to draft
-- as the next revision, to be approved again. A goods receipt records quantities against order lines;
-- a receipt that takes a line past what remains to be received waits for its own approval round
-- (subject GOODS_RECEIPT). Vendor bills (SOC-113) can point at an issued order. Nothing here is ever
-- deleted. Stacked on V62 (SOC-115 part 1). See docs/api/procurement.md.

CREATE TABLE purchase_order (
    tenant_id UUID NOT NULL REFERENCES society(id),
    id UUID NOT NULL,
    number INTEGER NOT NULL CHECK (number > 0),
    vendor_id UUID NOT NULL,
    -- An order from a purchase request names the request, its approved revision and that revision's
    -- selected quotation; a standalone order names none of them.
    request_id UUID,
    request_revision_id UUID,
    quotation_id UUID,
    order_date DATE NOT NULL,
    expected_delivery DATE,
    delivery_terms VARCHAR(500),
    payment_terms VARCHAR(500),
    -- Sums of the current lines' taxable amounts and GST; a deferred trigger checks them at commit.
    amount_minor BIGINT NOT NULL CHECK (amount_minor >= 0),
    gst_minor BIGINT NOT NULL CHECK (gst_minor >= 0),
    total_minor BIGINT GENERATED ALWAYS AS (amount_minor + gst_minor) STORED,
    status TEXT NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'SUBMITTED', 'ISSUED', 'PART_RECEIVED',
        'RECEIVED', 'CLOSED', 'CANCELLED')),
    revision INTEGER NOT NULL DEFAULT 1 CHECK (revision >= 1),
    -- The last revision that was approved; empty until the order is first issued.
    issued_revision INTEGER CHECK (issued_revision >= 1),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    cancelled_by UUID,
    cancelled_at TIMESTAMPTZ,
    cancel_reason VARCHAR(500),
    closed_by UUID,
    closed_at TIMESTAMPTZ,
    close_reason VARCHAR(500),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, number),
    FOREIGN KEY (tenant_id, vendor_id) REFERENCES vendor (tenant_id, id),
    FOREIGN KEY (tenant_id, request_id) REFERENCES purchase_request (tenant_id, id),
    FOREIGN KEY (tenant_id, request_revision_id) REFERENCES purchase_request_revision (tenant_id, id),
    FOREIGN KEY (tenant_id, quotation_id) REFERENCES quotation (tenant_id, id),
    CHECK (expected_delivery IS NULL OR expected_delivery >= order_date),
    CHECK ((request_id IS NULL) = (quotation_id IS NULL) AND (request_id IS NULL) = (request_revision_id IS NULL)),
    CHECK (issued_revision IS NULL OR issued_revision <= revision),
    CHECK (status IN ('DRAFT', 'SUBMITTED', 'CANCELLED') OR issued_revision IS NOT NULL),
    CHECK ((status = 'CANCELLED') = (cancelled_at IS NOT NULL AND cancelled_by IS NOT NULL
        AND cancel_reason IS NOT NULL AND length(btrim(cancel_reason)) > 0)),
    CHECK ((status = 'CLOSED') = (closed_at IS NOT NULL AND closed_by IS NOT NULL
        AND close_reason IS NOT NULL AND length(btrim(close_reason)) > 0))
);
CREATE INDEX ix_purchase_order_status ON purchase_order (tenant_id, status, created_at);
CREATE INDEX ix_purchase_order_vendor ON purchase_order (tenant_id, vendor_id);
-- A purchase request has at most one order that is not cancelled.
CREATE UNIQUE INDEX ux_purchase_order_request_live ON purchase_order (tenant_id, request_id)
    WHERE request_id IS NOT NULL AND status <> 'CANCELLED';

-- An order line keeps its id through every edit and amendment; receipts name it by that id.
CREATE TABLE purchase_order_line (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    order_id UUID NOT NULL,
    -- The line's position among the current lines; empty once the line is removed.
    line_no INTEGER CHECK (line_no BETWEEN 1 AND 100),
    -- The request line the quotation priced, for an order from a request.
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
    removed_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, order_id, line_no) DEFERRABLE INITIALLY DEFERRED,
    FOREIGN KEY (tenant_id, order_id) REFERENCES purchase_order (tenant_id, id),
    FOREIGN KEY (tenant_id, request_line_id) REFERENCES purchase_request_line (tenant_id, id),
    CHECK ((removed_at IS NULL) = (line_no IS NOT NULL)),
    CHECK (taxable_minor >= 0),
    CHECK (igst_minor = 0 OR (cgst_minor = 0 AND sgst_minor = 0))
);
CREATE INDEX ix_purchase_order_line_order ON purchase_order_line (tenant_id, order_id, line_no);

-- One row per submission: the terms frozen at that moment, the round that approves them and how it
-- ended. Only the outcome columns change, once.
CREATE TABLE purchase_order_revision (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    order_id UUID NOT NULL,
    revision INTEGER NOT NULL CHECK (revision >= 1),
    -- True when an earlier revision of the order was already issued.
    amendment BOOLEAN NOT NULL,
    terms JSONB NOT NULL,
    terms_digest CHAR(64) NOT NULL CHECK (terms_digest ~ '^[0-9a-f]{64}$'),
    amount_minor BIGINT NOT NULL CHECK (amount_minor >= 0),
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
    UNIQUE (tenant_id, order_id, revision),
    FOREIGN KEY (tenant_id, order_id) REFERENCES purchase_order (tenant_id, id),
    FOREIGN KEY (tenant_id, approval_round_id) REFERENCES approval_round (tenant_id, id),
    FOREIGN KEY (tenant_id, policy_id) REFERENCES approval_policy (tenant_id, id),
    CHECK ((outcome = 'PENDING') = (decided_at IS NULL)),
    CHECK ((outcome = 'REJECTED') <= (decision_reason IS NOT NULL AND decided_by IS NOT NULL))
);
CREATE UNIQUE INDEX ux_purchase_order_revision_pending ON purchase_order_revision (tenant_id, order_id)
    WHERE outcome = 'PENDING';

CREATE TABLE goods_receipt (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    number INTEGER NOT NULL CHECK (number > 0),
    order_id UUID NOT NULL,
    received_on DATE NOT NULL,
    note VARCHAR(500),
    status TEXT NOT NULL CHECK (status IN ('RECORDED', 'PENDING_APPROVAL', 'REJECTED', 'REVERSED')),
    -- The value, including GST, of the quantity beyond what remained on the order lines.
    excess_minor BIGINT NOT NULL DEFAULT 0 CHECK (excess_minor >= 0),
    -- The over-receipt round, for a receipt that took a line past what remained.
    approval_round_id UUID,
    policy_id UUID,
    policy_version INTEGER CHECK (policy_version >= 1),
    terms_digest CHAR(64) CHECK (terms_digest ~ '^[0-9a-f]{64}$'),
    decided_by UUID,
    decided_at TIMESTAMPTZ,
    decision_reason VARCHAR(500),
    recorded_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    reversed_by UUID,
    reversed_at TIMESTAMPTZ,
    reverse_reason VARCHAR(500),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, number),
    FOREIGN KEY (tenant_id, order_id) REFERENCES purchase_order (tenant_id, id),
    FOREIGN KEY (tenant_id, approval_round_id) REFERENCES approval_round (tenant_id, id),
    FOREIGN KEY (tenant_id, policy_id) REFERENCES approval_policy (tenant_id, id),
    CHECK ((approval_round_id IS NULL) = (policy_id IS NULL) AND (approval_round_id IS NULL) = (terms_digest IS NULL)
        AND (approval_round_id IS NULL) = (policy_version IS NULL)),
    CHECK (status <> 'PENDING_APPROVAL' OR (approval_round_id IS NOT NULL AND decided_at IS NULL)),
    CHECK (approval_round_id IS NULL OR status = 'PENDING_APPROVAL' OR decided_at IS NOT NULL),
    CHECK (status <> 'REJECTED' OR (decided_by IS NOT NULL AND decision_reason IS NOT NULL)),
    CHECK ((status = 'REVERSED') = (reversed_at IS NOT NULL AND reversed_by IS NOT NULL
        AND reverse_reason IS NOT NULL AND length(btrim(reverse_reason)) > 0))
);
CREATE INDEX ix_goods_receipt_order ON goods_receipt (tenant_id, order_id, created_at, id);
-- An order has at most one receipt waiting for over-receipt approval.
CREATE UNIQUE INDEX ux_goods_receipt_pending ON goods_receipt (tenant_id, order_id) WHERE status = 'PENDING_APPROVAL';

CREATE TABLE goods_receipt_line (
    tenant_id UUID NOT NULL,
    receipt_id UUID NOT NULL,
    line_no INTEGER NOT NULL CHECK (line_no BETWEEN 1 AND 100),
    order_line_id UUID NOT NULL,
    qty NUMERIC(12, 3) NOT NULL CHECK (qty > 0),
    -- Ordered less recorded on this order line when the receipt was made; the database sets it.
    remaining_before NUMERIC(12, 3) NOT NULL,
    excess_qty NUMERIC(12, 3) GENERATED ALWAYS AS (GREATEST(qty - GREATEST(remaining_before, 0), 0)) STORED,
    PRIMARY KEY (tenant_id, receipt_id, line_no),
    UNIQUE (tenant_id, receipt_id, order_line_id),
    FOREIGN KEY (tenant_id, receipt_id) REFERENCES goods_receipt (tenant_id, id),
    FOREIGN KEY (tenant_id, order_line_id) REFERENCES purchase_order_line (tenant_id, id)
);
CREATE INDEX ix_goods_receipt_line_order_line ON goods_receipt_line (tenant_id, order_line_id);

-- Vendor bills point at an order of the same vendor that has been issued.
ALTER TABLE vendor_bill ADD CONSTRAINT vendor_bill_po_fk
    FOREIGN KEY (tenant_id, po_id) REFERENCES purchase_order (tenant_id, id);
CREATE INDEX ix_vendor_bill_po ON vendor_bill (tenant_id, po_id) WHERE po_id IS NOT NULL;

-- Guards ---------------------------------------------------------------------------------------------

-- The quantity recorded against an order line in receipts that count.
CREATE FUNCTION purchase_order_line_received(p_tenant UUID, p_line UUID) RETURNS NUMERIC
LANGUAGE sql STABLE SET search_path = public, pg_temp AS $$
    SELECT COALESCE(sum(line.qty), 0) FROM goods_receipt_line line
    JOIN goods_receipt receipt ON receipt.tenant_id = line.tenant_id AND receipt.id = line.receipt_id
    WHERE line.tenant_id = p_tenant AND line.order_line_id = p_line AND receipt.status = 'RECORDED'
$$;

-- What an order's vendor bills come to, including GST: every bill that is not cancelled, drafts included.
CREATE FUNCTION purchase_order_billed(p_tenant UUID, p_order UUID) RETURNS NUMERIC
LANGUAGE sql STABLE SET search_path = public, pg_temp AS $$
    SELECT COALESCE(sum(bill.gross_minor::numeric + bill.gst_input_minor), 0) FROM vendor_bill bill
    WHERE bill.tenant_id = p_tenant AND bill.po_id = p_order AND bill.status <> 'CANCELLED'
$$;

-- A new order: a request's order names its approved revision and that revision's selected quotation
-- from the same vendor, and starts as a draft at revision 1.
CREATE FUNCTION check_new_purchase_order() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF NEW.status <> 'DRAFT' OR NEW.revision <> 1 OR NEW.issued_revision IS NOT NULL THEN
        RAISE EXCEPTION 'a purchase order starts as a draft at revision 1' USING ERRCODE = '23514';
    END IF;
    IF NEW.request_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM purchase_request request
            JOIN purchase_request_revision revision
                ON revision.tenant_id = request.tenant_id AND revision.request_id = request.id
            JOIN quotation ON quotation.tenant_id = revision.tenant_id AND quotation.id = revision.selected_quotation_id
            WHERE request.tenant_id = NEW.tenant_id AND request.id = NEW.request_id AND request.status = 'APPROVED'
              AND revision.id = NEW.request_revision_id AND revision.outcome = 'APPROVED'
              AND revision.selected_quotation_id = NEW.quotation_id AND quotation.vendor_id = NEW.vendor_id) THEN
        RAISE EXCEPTION 'an order from a purchase request needs the request approved and its selected quotation'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_order_new BEFORE INSERT ON purchase_order
    FOR EACH ROW EXECUTE FUNCTION check_new_purchase_order();

-- An order's header changes only as a draft; status moves only along the documented edges; the
-- revision rises by one when a rejection or an amendment returns it to draft.
CREATE FUNCTION guard_purchase_order() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    issued_states CONSTANT TEXT[] := ARRAY['ISSUED', 'PART_RECEIVED', 'RECEIVED'];
    new_total BIGINT;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a purchase order is never deleted; cancel it' USING ERRCODE = '23514';
    END IF;
    -- The generated total_minor is not computed yet in a BEFORE trigger.
    new_total := NEW.amount_minor + NEW.gst_minor;
    IF (NEW.tenant_id, NEW.id, NEW.number, NEW.vendor_id, NEW.request_id, NEW.request_revision_id, NEW.quotation_id,
            NEW.created_by, NEW.created_at)
            IS DISTINCT FROM (OLD.tenant_id, OLD.id, OLD.number, OLD.vendor_id, OLD.request_id,
            OLD.request_revision_id, OLD.quotation_id, OLD.created_by, OLD.created_at) THEN
        RAISE EXCEPTION 'a purchase order keeps its identity, vendor and request' USING ERRCODE = '23514';
    END IF;
    IF OLD.status IN ('CANCELLED', 'CLOSED') THEN
        RAISE EXCEPTION 'a cancelled or closed purchase order never changes' USING ERRCODE = '23514';
    END IF;
    IF (NEW.order_date, NEW.expected_delivery, NEW.delivery_terms, NEW.payment_terms, NEW.amount_minor, NEW.gst_minor)
            IS DISTINCT FROM
       (OLD.order_date, OLD.expected_delivery, OLD.delivery_terms, OLD.payment_terms, OLD.amount_minor, OLD.gst_minor)
       AND NOT (OLD.status = 'DRAFT' AND NEW.status = 'DRAFT') THEN
        RAISE EXCEPTION 'a purchase order''s terms change only while it is a draft' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> NEW.status AND NOT (
            (OLD.status = 'DRAFT' AND NEW.status IN ('SUBMITTED', 'CANCELLED'))
            OR (OLD.status = 'SUBMITTED' AND (NEW.status = ANY (issued_states) OR NEW.status IN ('DRAFT', 'CANCELLED')))
            OR (OLD.status = ANY (issued_states) AND (NEW.status = ANY (issued_states)
                OR NEW.status IN ('DRAFT', 'CLOSED', 'CANCELLED')))) THEN
        RAISE EXCEPTION 'invalid purchase order status change' USING ERRCODE = '23514';
    END IF;
    IF NEW.revision IS DISTINCT FROM (CASE WHEN NEW.status = 'DRAFT' AND OLD.status <> 'DRAFT'
            THEN OLD.revision + 1 ELSE OLD.revision END) THEN
        RAISE EXCEPTION 'a purchase order''s revision rises by one only when it returns to draft'
            USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'SUBMITTED' AND NEW.status = ANY (issued_states) THEN
        IF NEW.issued_revision IS DISTINCT FROM NEW.revision OR NOT EXISTS (
                SELECT 1 FROM purchase_order_revision revision
                WHERE revision.tenant_id = NEW.tenant_id AND revision.order_id = NEW.id
                  AND revision.revision = NEW.revision AND revision.outcome = 'APPROVED') THEN
            RAISE EXCEPTION 'an order is issued only by the approval of its current revision' USING ERRCODE = '23514';
        END IF;
        -- This update holds the order's row lock, which check_vendor_bill_order also takes, so a bill
        -- entered at the same moment is either counted here or checked against the new total.
        IF purchase_order_billed(NEW.tenant_id, NEW.id) > new_total THEN
            RAISE EXCEPTION 'an amendment cannot be issued below the order''s vendor bills that are not cancelled'
                USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.issued_revision IS DISTINCT FROM OLD.issued_revision THEN
        RAISE EXCEPTION 'an order''s issued revision changes only when a revision is approved' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'SUBMITTED' AND OLD.status = 'DRAFT' AND NOT EXISTS (
            SELECT 1 FROM purchase_order_revision revision
            WHERE revision.tenant_id = NEW.tenant_id AND revision.order_id = NEW.id
              AND revision.revision = NEW.revision AND revision.outcome = 'PENDING'
              AND revision.amount_minor = new_total) THEN
        RAISE EXCEPTION 'a submission needs its frozen revision' USING ERRCODE = '23514';
    END IF;
    IF NEW.status <> OLD.status AND NEW.status IN ('DRAFT', 'CLOSED', 'CANCELLED') AND EXISTS (
            SELECT 1 FROM goods_receipt receipt
            WHERE receipt.tenant_id = NEW.tenant_id AND receipt.order_id = NEW.id
              AND receipt.status = 'PENDING_APPROVAL') THEN
        RAISE EXCEPTION 'an order with a receipt waiting for approval cannot be amended, closed or cancelled'
            USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'CANCELLED' AND OLD.status <> 'CANCELLED' THEN
        IF EXISTS (SELECT 1 FROM goods_receipt receipt
                   WHERE receipt.tenant_id = NEW.tenant_id AND receipt.order_id = NEW.id AND receipt.status = 'RECORDED') THEN
            RAISE EXCEPTION 'an order with recorded receipts cannot be cancelled; close it' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT 1 FROM vendor_bill bill
                   WHERE bill.tenant_id = NEW.tenant_id AND bill.po_id = NEW.id AND bill.status <> 'CANCELLED') THEN
            RAISE EXCEPTION 'an order with vendor bills that are not cancelled cannot be cancelled'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_order_guard BEFORE UPDATE OR DELETE ON purchase_order
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_order();

-- Order lines change only while their order is a draft; they are removed, never deleted; a line
-- never goes below the quantity already received against it.
CREATE FUNCTION guard_purchase_order_line() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    order_status TEXT;
    received NUMERIC;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a purchase order line is never deleted; remove it' USING ERRCODE = '23514';
    END IF;
    SELECT purchase_order.status INTO order_status FROM purchase_order
    WHERE purchase_order.tenant_id = NEW.tenant_id AND purchase_order.id = NEW.order_id;
    IF order_status IS DISTINCT FROM 'DRAFT' THEN
        RAISE EXCEPTION 'a purchase order''s lines change only while it is a draft' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.removed_at IS NOT NULL THEN
            RAISE EXCEPTION 'a purchase order line starts current' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.tenant_id, NEW.id, NEW.order_id, NEW.request_line_id)
            IS DISTINCT FROM (OLD.tenant_id, OLD.id, OLD.order_id, OLD.request_line_id) THEN
        RAISE EXCEPTION 'a purchase order line keeps its identity' USING ERRCODE = '23514';
    END IF;
    IF OLD.removed_at IS NOT NULL THEN
        RAISE EXCEPTION 'a removed purchase order line never changes' USING ERRCODE = '23514';
    END IF;
    received := purchase_order_line_received(NEW.tenant_id, NEW.id);
    IF NEW.removed_at IS NOT NULL AND received > 0 THEN
        RAISE EXCEPTION 'a purchase order line with received quantity cannot be removed' USING ERRCODE = '23514';
    END IF;
    IF NEW.qty < OLD.qty AND NEW.qty < received THEN
        RAISE EXCEPTION 'a purchase order line cannot go below the quantity already received' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_order_line_guard BEFORE INSERT OR UPDATE OR DELETE ON purchase_order_line
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_order_line();

-- At commit, an order's amounts are the sums of its current lines, and it has at least one.
CREATE FUNCTION check_purchase_order_totals() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    target UUID;
    line_count INTEGER;
    line_amount BIGINT;
    line_gst BIGINT;
    header_amount BIGINT;
    header_gst BIGINT;
BEGIN
    -- Branches, not one CASE: a row of the other table has no such field.
    IF TG_TABLE_NAME = 'purchase_order' THEN
        target := NEW.id;
    ELSE
        target := NEW.order_id;
    END IF;
    SELECT purchase_order.amount_minor, purchase_order.gst_minor INTO header_amount, header_gst FROM purchase_order
    WHERE purchase_order.tenant_id = NEW.tenant_id AND purchase_order.id = target;
    SELECT count(*), COALESCE(sum(line.taxable_minor), 0),
           COALESCE(sum(line.cgst_minor + line.sgst_minor + line.igst_minor), 0)
    INTO line_count, line_amount, line_gst
    FROM purchase_order_line line
    WHERE line.tenant_id = NEW.tenant_id AND line.order_id = target AND line.removed_at IS NULL;
    IF line_count = 0 OR header_amount IS DISTINCT FROM line_amount OR header_gst IS DISTINCT FROM line_gst THEN
        RAISE EXCEPTION 'a purchase order needs lines whose amounts add up to its amount and GST'
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER purchase_order_totals AFTER INSERT OR UPDATE ON purchase_order
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_purchase_order_totals();
CREATE CONSTRAINT TRIGGER purchase_order_line_totals AFTER INSERT OR UPDATE ON purchase_order_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_purchase_order_totals();

-- A revision's frozen terms never change; its outcome is set once.
CREATE FUNCTION guard_purchase_order_revision() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a purchase order revision is never deleted' USING ERRCODE = '23514';
    END IF;
    IF (NEW.tenant_id, NEW.id, NEW.order_id, NEW.revision, NEW.amendment, NEW.terms, NEW.terms_digest,
            NEW.amount_minor, NEW.submitted_by, NEW.submitted_at, NEW.approval_round_id, NEW.policy_id,
            NEW.policy_version)
       IS DISTINCT FROM
       (OLD.tenant_id, OLD.id, OLD.order_id, OLD.revision, OLD.amendment, OLD.terms, OLD.terms_digest,
            OLD.amount_minor, OLD.submitted_by, OLD.submitted_at, OLD.approval_round_id, OLD.policy_id,
            OLD.policy_version) THEN
        RAISE EXCEPTION 'a purchase order revision''s frozen terms never change' USING ERRCODE = '23514';
    END IF;
    IF OLD.outcome <> 'PENDING' THEN
        RAISE EXCEPTION 'a purchase order revision''s outcome is set once' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_order_revision_guard BEFORE UPDATE OR DELETE ON purchase_order_revision
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_order_revision();

-- A receipt is made against an issued order; only its status and decision columns change, along the
-- documented edges.
CREATE FUNCTION guard_goods_receipt() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'a goods receipt is never deleted; reverse it' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.status NOT IN ('RECORDED', 'PENDING_APPROVAL') OR NEW.decided_at IS NOT NULL THEN
            RAISE EXCEPTION 'a goods receipt starts recorded or waiting for approval' USING ERRCODE = '23514';
        END IF;
        IF NOT EXISTS (SELECT 1 FROM purchase_order
                       WHERE purchase_order.tenant_id = NEW.tenant_id AND purchase_order.id = NEW.order_id
                         AND purchase_order.status IN ('ISSUED', 'PART_RECEIVED', 'RECEIVED')) THEN
            RAISE EXCEPTION 'goods are received only against an issued purchase order' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF (NEW.tenant_id, NEW.id, NEW.number, NEW.order_id, NEW.received_on, NEW.note, NEW.excess_minor,
            NEW.approval_round_id, NEW.policy_id, NEW.policy_version, NEW.terms_digest, NEW.recorded_by, NEW.created_at)
            IS DISTINCT FROM (OLD.tenant_id, OLD.id, OLD.number, OLD.order_id, OLD.received_on, OLD.note,
            OLD.excess_minor, OLD.approval_round_id, OLD.policy_id, OLD.policy_version, OLD.terms_digest,
            OLD.recorded_by, OLD.created_at) THEN
        RAISE EXCEPTION 'a goods receipt''s quantities and terms never change' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> NEW.status AND NOT (
            (OLD.status = 'PENDING_APPROVAL' AND NEW.status IN ('RECORDED', 'REJECTED'))
            OR (OLD.status = 'RECORDED' AND NEW.status = 'REVERSED')) THEN
        RAISE EXCEPTION 'invalid goods receipt status change' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'PENDING_APPROVAL' AND (NEW.decided_by, NEW.decided_at, NEW.decision_reason)
            IS DISTINCT FROM (OLD.decided_by, OLD.decided_at, OLD.decision_reason) THEN
        RAISE EXCEPTION 'a goods receipt''s decision is set once' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'REVERSED' AND OLD.status = 'RECORDED' AND NOT EXISTS (
            SELECT 1 FROM purchase_order
            WHERE purchase_order.tenant_id = NEW.tenant_id AND purchase_order.id = NEW.order_id
              AND purchase_order.status IN ('ISSUED', 'PART_RECEIVED', 'RECEIVED')) THEN
        RAISE EXCEPTION 'a receipt is reversed only while its order is issued' USING ERRCODE = '23514';
    END IF;
    NEW.version := OLD.version + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER goods_receipt_guard BEFORE INSERT OR UPDATE OR DELETE ON goods_receipt
    FOR EACH ROW EXECUTE FUNCTION guard_goods_receipt();

-- Receipt lines are written once, with their receipt, against current lines of its order; the
-- database sets what remained on the line at that moment.
CREATE FUNCTION guard_goods_receipt_line() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    ordered NUMERIC;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'a goods receipt line never changes' USING ERRCODE = '23514';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM goods_receipt receipt
                   WHERE receipt.tenant_id = NEW.tenant_id AND receipt.id = NEW.receipt_id
                     AND receipt.created_at = now() AND receipt.status IN ('RECORDED', 'PENDING_APPROVAL')) THEN
        RAISE EXCEPTION 'goods receipt lines are written with their receipt' USING ERRCODE = '23514';
    END IF;
    SELECT line.qty INTO ordered FROM purchase_order_line line
    JOIN goods_receipt receipt ON receipt.tenant_id = line.tenant_id AND receipt.order_id = line.order_id
    WHERE line.tenant_id = NEW.tenant_id AND line.id = NEW.order_line_id AND receipt.id = NEW.receipt_id
      AND line.removed_at IS NULL;
    IF ordered IS NULL THEN
        RAISE EXCEPTION 'a goods receipt line names a current line of its order' USING ERRCODE = '23514';
    END IF;
    NEW.remaining_before := ordered - purchase_order_line_received(NEW.tenant_id, NEW.order_line_id);
    RETURN NEW;
END $$;
CREATE TRIGGER goods_receipt_line_guard BEFORE INSERT OR UPDATE OR DELETE ON goods_receipt_line
    FOR EACH ROW EXECUTE FUNCTION guard_goods_receipt_line();

-- At commit, a receipt that counts without an approved over-receipt keeps every one of its order
-- lines within the ordered quantity; a receipt with excess waits for approval.
CREATE FUNCTION check_goods_receipt_quantities() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    target UUID;
    receipt goods_receipt%ROWTYPE;
BEGIN
    IF TG_TABLE_NAME = 'goods_receipt' THEN
        target := NEW.id;
    ELSE
        target := NEW.receipt_id;
    END IF;
    SELECT * INTO receipt FROM goods_receipt
    WHERE goods_receipt.tenant_id = NEW.tenant_id AND goods_receipt.id = target;
    IF NOT EXISTS (SELECT 1 FROM goods_receipt_line line
                   WHERE line.tenant_id = receipt.tenant_id AND line.receipt_id = receipt.id) THEN
        RAISE EXCEPTION 'a goods receipt needs at least one line' USING ERRCODE = '23514';
    END IF;
    IF receipt.status = 'RECORDED' AND receipt.approval_round_id IS NULL AND EXISTS (
            SELECT 1 FROM goods_receipt_line line
            JOIN purchase_order_line ordered ON ordered.tenant_id = line.tenant_id AND ordered.id = line.order_line_id
            WHERE line.tenant_id = receipt.tenant_id AND line.receipt_id = receipt.id
              AND (line.excess_qty > 0
                   OR purchase_order_line_received(ordered.tenant_id, ordered.id) > ordered.qty)) THEN
        RAISE EXCEPTION 'a goods receipt cannot exceed the quantity that remains on the order without approval'
            USING ERRCODE = '23514';
    END IF;
    IF receipt.status = 'PENDING_APPROVAL' AND NOT EXISTS (
            SELECT 1 FROM goods_receipt_line line
            WHERE line.tenant_id = receipt.tenant_id AND line.receipt_id = receipt.id AND line.excess_qty > 0) THEN
        RAISE EXCEPTION 'only a receipt beyond the remaining quantity waits for approval' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER goods_receipt_quantities AFTER INSERT OR UPDATE ON goods_receipt
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_goods_receipt_quantities();
CREATE CONSTRAINT TRIGGER goods_receipt_line_quantities AFTER INSERT ON goods_receipt_line
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION check_goods_receipt_quantities();

-- A purchase request with an order that is not cancelled cannot be cancelled.
CREATE FUNCTION guard_purchase_request_orders() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
BEGIN
    IF NEW.status = 'CANCELLED' AND OLD.status <> 'CANCELLED' AND EXISTS (
            SELECT 1 FROM purchase_order
            WHERE purchase_order.tenant_id = NEW.tenant_id AND purchase_order.request_id = NEW.id
              AND purchase_order.status <> 'CANCELLED') THEN
        RAISE EXCEPTION 'a purchase request with a purchase order that is not cancelled cannot be cancelled'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_request_orders_guard BEFORE UPDATE OF status ON purchase_request
    FOR EACH ROW EXECUTE FUNCTION guard_purchase_request_orders();

-- A vendor bill names an order of its own vendor that has been issued and is not cancelled, and the
-- order's bills stay within the total of the last issued revision: an amendment that is a draft or waits
-- for approval does not count yet. A bill's order and amounts never change after it is recorded (V46).
CREATE FUNCTION check_vendor_bill_order() RETURNS trigger
LANGUAGE plpgsql SET search_path = public, pg_temp AS $$
DECLARE
    issued INTEGER;
    issued_total BIGINT;
BEGIN
    IF NEW.po_id IS NULL THEN
        RETURN NEW;
    END IF;
    -- Lock the order before reading its terms and bills: the later statements then see what a
    -- concurrent bill or the issue of an amendment committed.
    SELECT purchase_order.issued_revision INTO issued FROM purchase_order
    WHERE purchase_order.tenant_id = NEW.tenant_id AND purchase_order.id = NEW.po_id
      AND purchase_order.status <> 'CANCELLED'
    FOR UPDATE;
    SELECT revision.amount_minor INTO issued_total FROM purchase_order_revision revision
    WHERE revision.tenant_id = NEW.tenant_id AND revision.order_id = NEW.po_id AND revision.revision = issued
      AND revision.outcome = 'APPROVED' AND (revision.terms->>'vendorId')::uuid = NEW.vendor_id;
    IF issued_total IS NULL THEN
        RAISE EXCEPTION 'a vendor bill names an issued purchase order of the same vendor' USING ERRCODE = '23514';
    END IF;
    IF NEW.status <> 'CANCELLED' AND purchase_order_billed(NEW.tenant_id, NEW.po_id)
            + NEW.gross_minor + NEW.gst_input_minor > issued_total THEN
        RAISE EXCEPTION 'an order''s vendor bills cannot come to more than its issued total' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER vendor_bill_order_check BEFORE INSERT ON vendor_bill
    FOR EACH ROW EXECUTE FUNCTION check_vendor_bill_order();

-- Audit -----------------------------------------------------------------------------------------------

-- Extend the audit allowlist without removing actions introduced by earlier migrations.
DO $$
DECLARE existing_check TEXT;
BEGIN
    SELECT pg_get_expr(conbin, conrelid) INTO STRICT existing_check FROM pg_constraint
    WHERE conrelid = 'public.audit_log'::regclass AND conname = 'audit_log_action_check';
    ALTER TABLE audit_log DROP CONSTRAINT audit_log_action_check;
    EXECUTE format('ALTER TABLE audit_log ADD CONSTRAINT audit_log_action_check CHECK ((%s) OR action IN '
            || '(%L, %L, %L, %L, %L, %L, %L, %L, %L, %L))',
        existing_check, 'PURCHASE_ORDER_SUBMITTED', 'PURCHASE_ORDER_ISSUED', 'PURCHASE_ORDER_RETURNED',
        'PURCHASE_ORDER_AMENDMENT_STARTED', 'PURCHASE_ORDER_CANCELLED', 'PURCHASE_ORDER_CLOSED',
        'GOODS_RECEIPT_RECORDED', 'GOODS_RECEIPT_HELD', 'GOODS_RECEIPT_REJECTED', 'GOODS_RECEIPT_REVERSED');
END $$;

-- An order's submission, issue and return to draft use the revision's id as the operation id; an
-- amendment uses an id derived from the order and the new revision; a cancellation or close the order's.
CREATE FUNCTION audit_purchase_order() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    action_name TEXT;
    operation UUID;
BEGIN
    IF OLD.status IS NOT DISTINCT FROM NEW.status THEN
        RETURN NEW;
    END IF;
    IF OLD.status IN ('ISSUED', 'PART_RECEIVED', 'RECEIVED') AND NEW.status IN ('ISSUED', 'PART_RECEIVED', 'RECEIVED') THEN
        -- Receipts move these; the receipt's own entry is the record.
        RETURN NEW;
    END IF;
    IF NEW.status = 'CANCELLED' THEN
        action_name := 'PURCHASE_ORDER_CANCELLED';
        operation := NEW.id;
    ELSIF NEW.status = 'CLOSED' THEN
        action_name := 'PURCHASE_ORDER_CLOSED';
        operation := NEW.id;
    ELSIF NEW.status = 'DRAFT' AND OLD.status <> 'SUBMITTED' THEN
        action_name := 'PURCHASE_ORDER_AMENDMENT_STARTED';
        operation := md5(NEW.id::text || ':' || NEW.revision)::uuid;
    ELSE
        action_name := CASE WHEN NEW.status = 'SUBMITTED' THEN 'PURCHASE_ORDER_SUBMITTED'
            WHEN NEW.status = 'DRAFT' THEN 'PURCHASE_ORDER_RETURNED'
            ELSE 'PURCHASE_ORDER_ISSUED' END;
        SELECT revision.id INTO STRICT operation FROM public.purchase_order_revision revision
        WHERE revision.tenant_id = NEW.tenant_id AND revision.order_id = NEW.id
          AND revision.revision = OLD.revision;
    END IF;
    INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
    VALUES (NEW.tenant_id, action_name, operation, 'purchase_order', NEW.id);
    RETURN NEW;
END $$;
CREATE TRIGGER purchase_order_audit AFTER UPDATE OF status ON purchase_order
    FOR EACH ROW EXECUTE FUNCTION audit_purchase_order();

CREATE FUNCTION audit_goods_receipt() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, public AS $$
DECLARE
    action_name TEXT;
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.status IS NOT DISTINCT FROM NEW.status THEN
        RETURN NEW;
    END IF;
    action_name := CASE NEW.status
        WHEN 'RECORDED' THEN 'GOODS_RECEIPT_RECORDED'
        WHEN 'PENDING_APPROVAL' THEN 'GOODS_RECEIPT_HELD'
        WHEN 'REJECTED' THEN 'GOODS_RECEIPT_REJECTED'
        ELSE 'GOODS_RECEIPT_REVERSED' END;
    INSERT INTO public.audit_log (tenant_id, action, operation_id, resource_type, resource_id)
    VALUES (NEW.tenant_id, action_name, NEW.id, 'goods_receipt', NEW.id);
    RETURN NEW;
END $$;
CREATE TRIGGER goods_receipt_audit AFTER INSERT OR UPDATE OF status ON goods_receipt
    FOR EACH ROW EXECUTE FUNCTION audit_goods_receipt();

-- Row-level security and grants ---------------------------------------------------------------------

DO $$
DECLARE table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['purchase_order', 'purchase_order_line', 'purchase_order_revision',
            'goods_receipt', 'goods_receipt_line'] LOOP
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

GRANT SELECT, INSERT ON purchase_order, purchase_order_line, purchase_order_revision, goods_receipt,
    goods_receipt_line TO "${app_runtime_role}";
GRANT UPDATE (order_date, expected_delivery, delivery_terms, payment_terms, amount_minor, gst_minor, status, revision,
    issued_revision, cancelled_by, cancelled_at, cancel_reason, closed_by, closed_at, close_reason, version)
    ON purchase_order TO "${app_runtime_role}";
GRANT UPDATE (line_no, description, hsn_sac, qty, uom, rate_minor, discount_minor, cgst_minor, sgst_minor, igst_minor,
    removed_at) ON purchase_order_line TO "${app_runtime_role}";
GRANT UPDATE (outcome, decided_by, decided_at, decision_reason) ON purchase_order_revision TO "${app_runtime_role}";
GRANT UPDATE (status, decided_by, decided_at, decision_reason, reversed_by, reversed_at, reverse_reason, version)
    ON goods_receipt TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION purchase_order_line_received(UUID, UUID) TO "${app_runtime_role}";
GRANT EXECUTE ON FUNCTION purchase_order_billed(UUID, UUID) TO "${app_runtime_role}";
