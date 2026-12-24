-- A ESCOLHA DA PESSOA passa a ficar registrada na linha.
--
-- O DEFEITO. Dizer "isto não é movimentação própria", "isto não é da casa" ou
-- trazer de volta uma linha descartada só apagava a marca. A linha ficava igual
-- a uma que ninguém examinou, e a varredura seguinte (que roda sozinha depois
-- de cada importação) marcava de novo: receita e despesa de verdade saíam dos
-- totais contra a vontade de quem já tinha respondido.
--
-- O DESENHO. Uma coluna por tipo de escolha, com a hora em que a pessoa
-- respondeu. A resposta continua sendo a própria marca (internal_transfer,
-- ignored, family_transfer). Preenchida, nenhuma varredura nem o desfazer dela
-- altera aquela marca; a pessoa pode mudar de ideia quando quiser.
--
-- NULO é "a pessoa nunca opinou", e é o que vale para todo o histórico: a
-- escolha antiga não deixou rastro, então não há o que preencher.
--
-- V47 E NÃO V46: a V46 está em outro PR aberto. Sem flyway out-of-order, a V46
-- precisa entrar ANTES desta.
ALTER TABLE bank_transactions ADD COLUMN internal_decided_at TIMESTAMPTZ;
ALTER TABLE bank_transactions ADD COLUMN ignored_decided_at TIMESTAMPTZ;
ALTER TABLE bank_transactions ADD COLUMN family_decided_at TIMESTAMPTZ;
