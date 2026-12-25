-- SOC-51 (review of #62): outsourced staff, such as an accountant or a facility manager, join a
-- society through the ordinary onboarding request as STAFF: no unit, and only the staff roles.
ALTER TABLE society_membership DROP CONSTRAINT society_membership_type_valid;
ALTER TABLE society_membership ADD CONSTRAINT society_membership_type_valid
    CHECK (membership_type IN ('RESIDENT', 'SECURITY_GUARD', 'STAFF'));
