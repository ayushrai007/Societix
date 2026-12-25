-- SOC-33: each society has quiet hours, read in its own time zone (V25). Transactional and community
-- messages on WhatsApp or SMS wait until they end; emergency and action-required messages never wait.
ALTER TABLE society
    ADD COLUMN quiet_hours_start time NOT NULL DEFAULT '22:00',
    ADD COLUMN quiet_hours_end time NOT NULL DEFAULT '07:00',
    ADD CONSTRAINT society_quiet_hours_not_empty CHECK (quiet_hours_start <> quiet_hours_end);
