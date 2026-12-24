package br.com.economize.service;

import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A mesma transação que entrou por duas portas.
 *
 * <p>Medido no extrato real do dono em 07/09/2026: <b>18 lançamentos em dobro,
 * R$ 4.855 de um lado</b>. A assinatura é sempre a mesma e é o que dá confiança
 * ao pareamento:
 *
 * <ul>
 *   <li><b>Valor idêntico</b>, com sinal — não "parecido".</li>
 *   <li><b>Até um dia de diferença</b>: as duas fontes carimbam a data de forma
 *       diferente (o banco usa a data de lançamento, o arquivo a de efetivação).</li>
 *   <li><b>Um lado tem conta de origem e o outro não.</b> Este é o discriminante
 *       que separa duplicata de coincidência: quem tem {@code accountId} veio da
 *       conexão bancária, quem não tem veio de arquivo importado. Dois Pix de
 *       R$ 125 no mesmo dia para pessoas diferentes vêm os DOIS da mesma fonte,
 *       e por isso não casam aqui.</li>
 * </ul>
 *
 * <p><b>Qual lado sobrevive:</b> o que tem conta de origem. Ele carrega a
 * instituição, alimenta a tela de Cartões e o compartilhamento por conta na
 * Casa; a linha do arquivo é a mesma informação sem essa dimensão.
 *
 * <p><b>Marca, não apaga</b> — ver o comentário da V26. Apagar é irreversível, o
 * critério é heurístico, e reimportar o arquivo não desfaz (o upload é
 * idempotente por hash). O pedido do dono veio junto com "mas não pode faltar
 * nada", e marcar entrega o número certo sem perder a linha.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DuplicateTransactionService {

    /**
     * Janela do pareamento, em DIAS DE CALENDÁRIO. Um dia, e não dois: com dois,
     * um salário creditado na segunda e um Pix igual na quarta viram "duplicata".
     *
     * <p><b>Dia de calendário e não 24 horas</b>, e a diferença não é acadêmica:
     * medido na produção em 07/09/2026, o par de R$ 2.625,72 tem o lado da
     * conexão em 03/06 às 00:00 e o lado do arquivo em 04/06 às 00:05 — 24 h e
     * 5 min. Com a janela em duração, os 18 pares medidos viravam ZERO por causa
     * de cinco minutos que só existem porque cada importador carimba a hora de um
     * jeito. "Um dia de diferença" é o que a pessoa lê no extrato, e é isso que
     * a comparação precisa dizer.
     */
    static final long JANELA_DIAS = 1;

    /** Ver {@link #falamDoMesmo}: duas palavras de três letras ou mais. */
    private static final int MIN_PALAVRAS_EM_COMUM = 2;

    private final BankTransactionRepository bankTransactionRepository;
    private final UserRepository userRepository;

    /** Marca (ou desmarca) UMA linha à mão. Decisão do usuário: a varredura não a desfaz. */
    public BankTransaction setIgnored(String email, UUID transactionId, boolean ignored) {
        User user = requireUser(email);
        BankTransaction tx = bankTransactionRepository
                .findByIdAndUserId(transactionId, user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Transação não encontrada"));
        tx.setIgnored(ignored);
        tx.setIgnoredReason(ignored ? BankTransaction.IgnoredReason.USER : null);
        tx.setIgnoredDecidedAt(OffsetDateTime.now());
        return bankTransactionRepository.save(tx);
    }

    /**
     * Encontra os pares e marca o lado do arquivo.
     *
     * @param dryRun true = só relata, não grava. É o padrão de uso: o dono olha
     *               a lista antes de qualquer marca, porque o critério é
     *               heurístico e a conta é dele.
     */
    public Outcome sweep(String email, boolean dryRun) {
        return sweep(email, dryRun, null);
    }

    /**
     * A mesma varredura, só sobre o que uma importação trouxe e os candidatos
     * a par em volta.
     *
     * <p><b>Margem: {@link #JANELA_DIAS} de cada lado</b> — a distância que a
     * própria regra admite entre as duas pontas. A outra ponta de uma linha
     * importada no dia D só pode estar em D−1, D ou D+1, então o recorte
     * [primeiro dia importado − 1, último + 1] contém todo par possível de
     * toda linha importada.
     *
     * <p><b>Do que a igualdade com a varredura total depende</b>, dito às
     * claras porque o pareamento é guloso (cada linha da conexão fica com a
     * primeira linha de arquivo que serve, e a ordem importa): no histórico
     * que já estava gravado <b>não há par antigo com antigo por fazer</b> —
     * a última varredura total não achou mais nada. Valendo isso, todo par
     * novo tem ao menos uma ponta importada, as duas pontas estão no recorte,
     * e quem disputa uma linha importada também está. A ordem de leitura
     * (data decrescente) é a mesma da total.
     *
     * <p>Uma varredura só não garante essa condição: o lado da conexão nunca
     * é marcado e volta a ser candidato na passada seguinte (é o caso que
     * {@link #falamDoMesmo} descreve). E ela deixa de valer quando a faxina
     * anterior falhou, quando a pessoa desfez uma marca antiga pela tela ou
     * quando uma linha antiga ganhou conta de origem fora de uma importação.
     * Nesses casos o que ficou para trás fora do recorte não é repescado pela
     * importação seguinte — só pela faxina pedida à mão — e, no caso raro de
     * um par pendente encostado no recorte, uma linha importada pode casar
     * com uma ponta que a total daria a outra.
     *
     * @param janela o que a importação trouxe; nulo = histórico inteiro
     */
    public Outcome sweep(String email, boolean dryRun, HygieneWindow janela) {
        User user = requireUser(email);
        List<BankTransaction> all = janela == null
                ? bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId())
                : bankTransactionRepository
                        .findAllByUserIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
                                user.getId(), janela.from(JANELA_DIAS), janela.until(JANELA_DIAS));

        // Agrupa por valor exato: só quem tem o mesmo valor pode ser par, e isso
        // reduz a comparação de N² para a soma dos quadrados de grupos pequenos.
        //
        // A chave passa por stripTrailingZeros porque BigDecimal.equals compara
        // a ESCALA: R$ 320,57 gravado como 320.5700 pelo conector e como 320.57
        // pelo leitor de arquivo são valores iguais e chaves diferentes, e cada
        // um cairia no seu próprio balde — justamente os dois lados que este
        // serviço existe para juntar.
        Map<BigDecimal, List<BankTransaction>> porValor = new LinkedHashMap<>();
        for (BankTransaction tx : all) {
            if (tx.isIgnored()) continue;
            porValor.computeIfAbsent(tx.getAmount().stripTrailingZeros(), k -> new ArrayList<>()).add(tx);
        }

        List<Pair> pares = new ArrayList<>();
        List<UUID> marcar = new ArrayList<>();
        for (List<BankTransaction> mesmoValor : porValor.values()) {
            if (mesmoValor.size() < 2) continue;
            List<BankTransaction> comConta = mesmoValor.stream()
                    .filter(t -> t.getAccountId() != null).toList();
            // Só o lado do arquivo é marcado, então só nele a decisão da pessoa
            // tira a linha do pareamento: a que ela trouxe de volta não é cópia
            List<BankTransaction> semConta = new ArrayList<>(mesmoValor.stream()
                    .filter(t -> t.getAccountId() == null && t.getIgnoredDecidedAt() == null).toList());

            for (BankTransaction conector : comConta) {
                BankTransaction par = null;
                for (BankTransaction arquivo : semConta) {
                    long dias = Math.abs(ChronoUnit.DAYS.between(
                            conector.getDate().toLocalDate(), arquivo.getDate().toLocalDate()));
                    if (dias <= JANELA_DIAS && falamDoMesmo(conector, arquivo)) {
                        par = arquivo;
                        break;
                    }
                }
                // um lado só pode ser pareado uma vez: sem isto, três linhas de
                // R$ 12 no mesmo dia gerariam pares cruzados e marcariam demais
                if (par == null) continue;
                semConta.remove(par);
                pares.add(new Pair(conector.getId(), par.getId(), conector.getAmount(),
                        conector.getDate().toLocalDate().toString(),
                        par.getDate().toLocalDate().toString(),
                        conector.getDescription(), par.getDescription()));
                marcar.add(par.getId());
            }
        }

        if (!dryRun && !marcar.isEmpty()) {
            bankTransactionRepository.markAsIgnoredDuplicate(user.getId(), marcar);
        }
        BigDecimal volume = pares.stream()
                .map(p -> p.amount().abs())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        log.info("Varredura de duplicatas: {} par(es), volume {}, dryRun={}, user={}",
                pares.size(), volume, dryRun, user.getId());
        return new Outcome(all.size(), pares.size(), volume, dryRun, pares);
    }

    /**
     * As duas linhas descrevem o MESMO fato?
     *
     * <p>Valor idêntico e um dia de diferença não bastam, e isso foi medido: no
     * extrato do dono, 03 e 04/06 têm <b>duas</b> saídas de R$ 416,78 do lado do
     * arquivo — "Pagamento de fatura" e "Pix enviado - Norberto Valim Prates",
     * que são as duas pernas do mesmo dinheiro, não a mesma linha. Rodando a
     * varredura de novo depois de marcar o par certo, a linha da conexão sobrava
     * e casava com a perna errada.
     *
     * <p>O critério é <b>duas palavras de três letras ou mais em comum</b>. As
     * duas fontes escrevem o mesmo lançamento de jeitos diferentes ("Pix
     * enviado: Cp :54811417-PUSHINPAY" e "Pix enviado - Pushinpay"), mas sempre
     * com o mesmo começo; e "pagamento de fatura" contra "pix enviado norberto"
     * não compartilha nada com três letras — "de" não conta, e é por isso que o
     * piso é de três.
     */
    private boolean falamDoMesmo(BankTransaction a, BankTransaction b) {
        Set<String> tokensA = tokens(a.getDescription());
        if (tokensA.isEmpty()) return false;
        int comuns = 0;
        for (String token : tokens(b.getDescription())) {
            if (tokensA.contains(token) && ++comuns >= MIN_PALAVRAS_EM_COMUM) return true;
        }
        return false;
    }

    private Set<String> tokens(String descricao) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String pedaco : CounterpartyMatcher.normalize(descricao).split(" ")) {
            if (pedaco.length() >= 3) tokens.add(pedaco);
        }
        return tokens;
    }

    private User requireUser(String email) {
        return userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("Usuário não encontrado"));
    }

    /**
     * @param kept      id do lado que fica (o que tem conta de origem)
     * @param ignoredId id do lado marcado (o que veio de arquivo)
     */
    public record Pair(UUID kept, UUID ignoredId, BigDecimal amount,
                       String keptDate, String ignoredDate,
                       String keptDescription, String ignoredDescription) {
    }

    /**
     * @param scanned quantos lançamentos foram examinados
     * @param pairs   quantos pares foram encontrados
     * @param volume  soma dos valores em módulo de UM lado dos pares
     * @param dryRun  true = nada foi gravado, é só o relatório
     */
    public record Outcome(int scanned, int pairs, BigDecimal volume, boolean dryRun,
                          List<Pair> details) {

        /**
         * As linhas que ESTA passada descartou — o lado do arquivo de cada par.
         *
         * <p>Só o descartado, nunca o que ficou: o desfazer do EC-202 solta a
         * marca de "ignorada", e a linha mantida nunca a recebeu.
         */
        public List<UUID> discardedIds() {
            return details.stream().map(Pair::ignoredId).toList();
        }
    }
}
