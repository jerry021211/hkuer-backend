ALTER TABLE outbox_event
    ADD COLUMN claim_token varchar(32) NULL,
    ADD COLUMN lease_until datetime(3) NULL,
    ADD KEY idx_outbox_lease (status, lease_until);
