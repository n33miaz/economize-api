-- The amount of a purchase made in another currency, kept as the bank sent it.
--
-- `amount` is the value in the currency of the account, and each transaction is
-- converted at the rate of its own day. A purchase and its full refund can
-- therefore have different values in `amount` and still be the same money. The
-- original amount is what proves it.
--
-- NULL means "not in another currency, or not informed". Existing rows stay
-- NULL: their original currency was never recorded.
ALTER TABLE bank_transactions ADD COLUMN original_amount NUMERIC(19, 4);
ALTER TABLE bank_transactions ADD COLUMN original_currency VARCHAR(3);

COMMENT ON COLUMN bank_transactions.original_amount IS
    'Amount in the currency of the purchase, with the same sign as amount; null when it was not converted';
COMMENT ON COLUMN bank_transactions.original_currency IS
    'ISO 4217 code of original_amount';
