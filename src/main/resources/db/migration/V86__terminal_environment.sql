-- A paired runtime owns a dedicated schema, never a switchable global trading flag.
CREATE TABLE quant_terminal_environment (
    slot INT NOT NULL PRIMARY KEY,
    exchange_mode VARCHAR(12) NOT NULL
);
