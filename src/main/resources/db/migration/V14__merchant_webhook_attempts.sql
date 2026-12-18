-- One row per delivery attempt of a merchant event (ADR 030), written with the attempt's outcome. merchant_events keeps
-- only the latest status code and error; this keeps the history, so a failing endpoint can be diagnosed from what it
-- answered over time. Only the destination's scheme, host and port are kept: a shop's full URL can carry a token.

create table merchant_webhook_attempts (
    id                 uuid                        not null primary key,
    event_id           uuid                        not null,
    merchant_id        varchar(100)                not null,
    payment_intent_id  uuid                        not null,
    attempt_number     integer                     not null,
    destination        varchar(300)                not null,
    succeeded          boolean                     not null,
    status_code        integer,
    error              varchar(1000),
    duration_ms        bigint                      not null,
    event_status       varchar(16)                 not null,
    attempted_at       timestamp(6) with time zone not null,
    constraint fk_webhook_attempt_event foreign key (event_id) references merchant_events (id)
);
create index idx_webhook_attempt_event on merchant_webhook_attempts (event_id, attempted_at);
create index idx_webhook_attempt_merchant on merchant_webhook_attempts (merchant_id, attempted_at);
create index idx_webhook_attempt_payment on merchant_webhook_attempts (payment_intent_id, attempted_at);
