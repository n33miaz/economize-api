-- Dado inventado para o ensaio de restauração. Nada aqui veio de conta real.
BEGIN;

INSERT INTO users (name, email, password)
SELECT 'Pessoa ' || i, 'pessoa' || i || '@example.test', 'hash-inventado-' || i
FROM generate_series(1, 20) i;

-- Acento, aspas, tabulação, quebra de linha, barra e nulo: o que uma cópia
-- malfeita estraga sem mudar a contagem de linhas
INSERT INTO bank_transactions (user_id, transaction_id, type, amount, description, date)
SELECT u.id, 'fit-' || i, CASE WHEN i % 3 = 0 THEN 'CREDIT' ELSE 'DEBIT' END, i * 1.0137,
       CASE i % 4 WHEN 0 THEN NULL
                  WHEN 1 THEN E'Açaí "d''água"\t\\ ' || i
                  WHEN 2 THEN E'duas\nlinhas ' || i
                  ELSE 'MARCADOR-DO-ENSAIO ' || md5(i::text) END,
       TIMESTAMPTZ '2026-01-01 12:00+00' + i * INTERVAL '1 hour'
FROM users u CROSS JOIN generate_series(1, 1000) i;

INSERT INTO transactions (user_id, asset_code, type, quantity, price_at_transaction)
SELECT id, 'TESTE' || i, 'BUY', i + 0.12345678, 10.5 * i
FROM users CROSS JOIN generate_series(1, 5) i;

-- Coluna cifrada pela aplicação: aqui só o formato, com conteúdo inventado
INSERT INTO user_mfa (user_id, secret_cipher)
SELECT id, 'v1:k1:' || md5(name) || ':' || md5(email) FROM users;

COMMIT;
