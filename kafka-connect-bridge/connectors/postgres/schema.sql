BEGIN;

CREATE SCHEMA IF NOT EXISTS bridge;

CREATE TABLE IF NOT EXISTS bridge.outbox
(
    id
    bigint
    GENERATED
    ALWAYS AS
    IDENTITY
(
    CACHE
    1
) PRIMARY KEY,
    payload text NOT NULL
    );

CREATE
OR REPLACE FUNCTION bridge.serialize_outbox_inserts() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM
pg_advisory_xact_lock(TG_RELID::bigint);
RETURN NULL;
END;
$$;

CREATE
OR REPLACE TRIGGER serialize_outbox_inserts
BEFORE INSERT ON bridge.outbox
FOR EACH STATEMENT EXECUTE FUNCTION bridge.serialize_outbox_inserts();

CREATE TABLE IF NOT EXISTS bridge.inbox
(
    kafka_topic
    text
    NOT
    NULL,
    kafka_partition
    integer
    NOT
    NULL,
    kafka_offset
    bigint
    NOT
    NULL,
    payload
    text
    NOT
    NULL,
    PRIMARY
    KEY
(
    kafka_topic,
    kafka_partition,
    kafka_offset
)
    );

COMMIT;
