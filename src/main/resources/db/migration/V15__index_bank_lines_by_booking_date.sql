-- Bank lines are searched by booking date range (with or without an amount) when no payout reference is known,
-- for example a credit that arrived without one: read the days asked for, not every line ever imported.
create index idx_bank_line_booking on bank_statement_lines (booking_date);
