package com.societix.platform.identity.internal;

/**
 * SQL for the units a membership {@code sm} is tied to today: the ones the member lives in or looks after
 * (an open stay) and the ones they own today, lived in or not (SOC-17). Lists, labels and unit filters use
 * it, so an owner who lives elsewhere is not left out (review of #64).
 */
final class MemberUnits {

    /** The ids of those units, as a subquery over the outer {@code society_membership sm}. */
    static final String CURRENT_UNIT_IDS = """
            SELECT uo.unit_id FROM unit_occupancy uo
            WHERE uo.tenant_id = sm.tenant_id AND uo.membership_id = sm.id AND uo.ended_at IS NULL
            UNION
            SELECT o.unit_id FROM unit_ownership o
            WHERE o.tenant_id = sm.tenant_id AND o.membership_id = sm.id
              AND o.starts_on <= (now() AT TIME ZONE 'Asia/Kolkata')::date
              AND (o.ends_on IS NULL OR o.ends_on > (now() AT TIME ZONE 'Asia/Kolkata')::date)""";

    /** Their labels in order, as a {@code varchar[]} column named {@code unit_labels}. */
    static final String LABELS_COLUMN = "COALESCE((SELECT array_agg(su.unit_label ORDER BY su.unit_label) "
            + "FROM society_unit su WHERE su.tenant_id = sm.tenant_id AND su.id IN (" + CURRENT_UNIT_IDS + ")), "
            + "ARRAY[]::varchar[]) AS unit_labels";

    /** A condition that one of them is the unit given as the next argument. */
    static final String HAS_UNIT = " AND ? IN (" + CURRENT_UNIT_IDS + ")";

    /** A condition that one of their labels matches the {@code ILIKE} pattern given as the next argument. */
    static final String HAS_LABEL_LIKE = " AND EXISTS (SELECT 1 FROM society_unit su WHERE su.tenant_id = sm.tenant_id "
            + "AND su.id IN (" + CURRENT_UNIT_IDS + ") AND su.unit_label ILIKE ? ESCAPE '\\')";

    private MemberUnits() {}
}
