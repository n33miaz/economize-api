package br.com.economize.service;

import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.UUID;

/**
 * Dinheiro do titular trocando de bolso — e como dizer isso ao app.
 *
 * <p>O problema que este serviço resolve foi medido no extrato real: em agosto,
 * a renda da casa apareceu <b>R$ 2.191 acima</b> da renda de verdade do casal, e
 * a diferença inteira era dinheiro andando entre contas da mesma pessoa. Um Pix
 * que sai do Inter e chega no Mercado Pago é UM movimento; importados os dois
 * extratos, ele conta como uma despesa e uma receita que nunca existiram.
 *
 * <p>Até aqui, {@code internal_transfer} só era marcado na importação, e só para
 * a perna de cartão que o conector sabia identificar (V15/EC-106). Não havia
 * detecção de "Pix meu para mim mesmo" nem jeito de o usuário dizer
 * "essa linha é minha" — a recomendação de produto Q9 do registro 59 pedia
 * exatamente este botão, e ele nunca foi feito.
 *
 * <p><b>O sinal usado é o nome do próprio titular na descrição</b>, e é forte por
 * construção: o extrato escreve a contraparte do Pix, então "Pix recebido -
 * Norberto Valim Prates" na conta do Norberto é ele pagando a si mesmo. Exige o
 * nome com <b>pelo menos dois tokens</b> (nome + sobrenome): um "Ana" solto
 * casaria com qualquer Ana do país.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InternalTransferService {

    private final BankTransactionRepository bankTransactionRepository;
    private final UserRepository userRepository;

    /**
     * Marca (ou desmarca) UMA linha como movimentação entre contas do titular.
     * É a decisão do usuário, e por isso vence qualquer heurística: nada aqui
     * volta atrás sozinho depois.
     */
    public BankTransaction setInternal(String email, UUID transactionId, boolean internal) {
        User user = requireUser(email);
        BankTransaction tx = bankTransactionRepository
                .findByIdAndUserId(transactionId, user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Transação não encontrada"));
        tx.setInternalTransfer(internal);
        tx.setInternalDecidedAt(OffsetDateTime.now());
        return bankTransactionRepository.save(tx);
    }

    /**
     * Varre o histórico e marca as transferências em que a contraparte é o
     * próprio titular.
     *
     * <p>Não desmarca nada, e pula a linha sobre a qual o usuário já decidiu,
     * nos dois sentidos: a que ele desmarcou continua desmarcada. Assim rodar
     * duas vezes é seguro, e uma decisão manual nunca é desfeita aqui.
     */
    public Outcome reconcileByOwnName(String email) {
        return reconcileByOwnName(email, null);
    }

    /**
     * A mesma varredura, só sobre o que uma importação trouxe.
     *
     * <p><b>Margem zero</b>, e o resultado para as linhas importadas é o da
     * varredura total: a regra olha UMA linha de cada vez (a descrição dela e
     * o nome do titular) e nunca compara duas linhas entre si. O que a linha
     * de ontem diz não muda o que se decide sobre a de hoje.
     *
     * <p>O que deixa de acontecer aqui é a repescagem do histórico: se o
     * titular corrigir o nome no cadastro, as linhas antigas só são
     * reexaminadas pela faxina pedida à mão — a importação seguinte não as
     * revisita mais.
     *
     * @param janela o que a importação trouxe; nulo = histórico inteiro
     */
    public Outcome reconcileByOwnName(String email, HygieneWindow janela) {
        User user = requireUser(email);
        List<String> tokens = CounterpartyMatcher.nameTokens(user.getName());
        if (tokens.size() < 2) {
            // Sem nome completo no cadastro não há sinal: responder "zero" é
            // honesto, inventar um casamento por primeiro nome não é
            log.info("Varredura de movimentação própria sem nome completo, user={}", user.getId());
            return new Outcome(0, 0, false);
        }

        List<BankTransaction> all = janela == null
                ? bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId())
                : bankTransactionRepository
                        .findAllByUserIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
                                user.getId(), janela.from(0), janela.until(0));
        Set<UUID> toMark = new LinkedHashSet<>();
        for (BankTransaction tx : all) {
            if (tx.isInternalTransfer() || tx.getInternalDecidedAt() != null) continue;
            String normalized = CounterpartyMatcher.normalize(tx.getDescription());
            if (normalized.isEmpty()) continue;
            if (!CounterpartyMatcher.TRANSFER_LIKE.matcher(normalized).find()) continue;
            if (!CounterpartyMatcher.carries(normalized, tokens)) continue;
            toMark.add(tx.getId());
        }

        if (!toMark.isEmpty()) {
            bankTransactionRepository.markAsInternalTransfer(user.getId(), toMark);
        }
        log.info("Varredura de movimentação própria: {} de {} lançamento(s) marcados, user={}",
                toMark.size(), all.size(), user.getId());
        return new Outcome(all.size(), toMark.size(), true, List.copyOf(toMark));
    }

    private User requireUser(String email) {
        return userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("Usuário não encontrado"));
    }

    /**
     * @param scanned      quantos lançamentos foram examinados
     * @param marked       quantos passaram a contar como movimentação própria
     * @param hasFullName  false = o cadastro não tem nome completo, e a
     *                     varredura não tinha sinal nenhum para usar
     * @param markedIds    QUAIS linhas esta passada marcou. Só as que ela
     *                     mudou — o que já estava marcado antes fica de fora,
     *                     senão o desfazer do EC-202 desfaria decisão alheia
     */
    public record Outcome(int scanned, int marked, boolean hasFullName, List<UUID> markedIds) {

        /** Para quem só quer os números: a varredura sem sinal nenhum. */
        public Outcome(int scanned, int marked, boolean hasFullName) {
            this(scanned, marked, hasFullName, List.of());
        }
    }
}
