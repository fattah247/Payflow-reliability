# 001 Use Monolith First

## Context

The project needs to prove payment reliability rules, not distributed systems orchestration.

## Decision

Use a modular monolith with clear package boundaries.

## Alternatives considered

- microservices
- event-driven split services

## Tradeoffs

It is less flashy than microservices, but easier to test deeply and to explain.

## Consequences

The repo stays small enough to run locally and still show serious backend judgment.
