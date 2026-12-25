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
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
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
 *   <li><b>Um lado veio da conexão bancária e o outro não</b>, pelo que a
 *       importação gravou ({@link BankTransaction#importSource()}) e não por ter
 *       conta: o arquivo também ganha conta quando a pessoa diz de qual ele é.
 *       Dois Pix de R$ 125 no mesmo dia para pessoas diferentes, vindos os DOIS
 *       da mesma fonte, não casam aqui.</li>
 *   <li><b>Nunca entre duas contas conhecidas e diferentes.</b></li>
 *   <li><b>A descrição fala do mesmo fato</b> — ver {@link #falamDoMesmo}. O
 *       arquivo pode ser de outro banco, ou de dias que a conexão não cobre, e
 *       aí a origem diferente sozinha não prova nada.</li>
 * </ul>
 *
 * <p><b>Na dúvida ficam as duas linhas:</b> a que sobra aparece no extrato e sai
 * com um toque; a despesa que some do total ninguém vê.
 *
 * <p><b>Qual lado sobrevive:</b> o que veio da conexão. Ele carrega a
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

    /**
     * Palavras que dizem COMO o dinheiro andou, e não com quem. Contam para
     * {@link #MIN_PALAVRAS_EM_COMUM}, mas não bastam sozinhas. Escritas como
     * {@link CounterpartyMatcher#normalize} as devolve: minúsculas, sem acento.
     */
    private static final Set<String> PALAVRAS_GENERICAS = Set.of(
            "pix", "ted", "doc", "transferencia", "pagamento", "compra",
            "debito", "credito", "cartao",
            "enviado", "enviada", "recebido", "recebida", "transferido", "transferida",
            "efetuado", "efetuada", "realizado", "realizada",
            "para", "pelo", "pela", "por", "com", "via");

    /**
     * Margem de leitura da varredura na janela: a linha importada está em D, a
     * conexão que serve a ela em D±1, e a cópia que essa conexão já descartou
     * em D±2. Sem ler esta última, a conexão pareceria livre.
     */
    private static final long MARGEM_LEITURA_DIAS = 2 * JANELA_DIAS;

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
     * <p><b>Margem: {@link #MARGEM_LEITURA_DIAS} de cada lado.</b> A outra
     * ponta de uma linha importada no dia D só pode estar em D−1, D ou D+1, e
     * a cópia que essa ponta já descartou, em D−2 a D+2. O recorte contém todo
     * par possível de toda linha importada e o que diz se ele ainda está livre.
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
     * <p>O lado da conexão nunca é marcado, e quem impede que ele descarte
     * outra linha na passada seguinte é {@link #conexoesLivres}. Quando o mesmo
     * valor se repete todo dia no mesmo lugar, a borda do recorte corta essa
     * sequência, e a conta de quem já foi gasto pode sair diferente da total.
     * A condição também deixa de valer quando a faxina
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
                                user.getId(), janela.from(MARGEM_LEITURA_DIAS),
                                janela.until(MARGEM_LEITURA_DIAS));

        // Agrupa por valor exato: só quem tem o mesmo valor pode ser par, e isso
        // reduz a comparação de N² para a soma dos quadrados de grupos pequenos.
        //
        // A chave passa por stripTrailingZeros porque BigDecimal.equals compara
        // a ESCALA: R$ 320,57 gravado como 320.5700 pelo conector e como 320.57
        // pelo leitor de arquivo são valores iguais e chaves diferentes, e cada
        // um cairia no seu próprio balde — justamente os dois lados que este
        // serviço existe para juntar.
        Map<BigDecimal, List<BankTransaction>> porValor = new LinkedHashMap<>();
        Map<BigDecimal, List<BankTransaction>> descartadasPorValor = new HashMap<>();
        for (BankTransaction tx : all) {
            Map<BigDecimal, List<BankTransaction>> destino = porValor;
            if (tx.isIgnored()) {
                if (tx.getIgnoredReason() != BankTransaction.IgnoredReason.DUPLICATE) continue;
                destino = descartadasPorValor;
            }
            destino.computeIfAbsent(tx.getAmount().stripTrailingZeros(), k -> new ArrayList<>()).add(tx);
        }

        List<Pair> pares = new ArrayList<>();
        List<UUID> marcar = new ArrayList<>();
        for (Map.Entry<BigDecimal, List<BankTransaction>> grupo : porValor.entrySet()) {
            List<BankTransaction> mesmoValor = grupo.getValue();
            if (mesmoValor.size() < 2) continue;
            // Só o lado do arquivo é marcado, então só nele a decisão da pessoa
            // tira a linha do pareamento: a que ela trouxe de volta não é cópia
            List<BankTransaction> doArquivo = new ArrayList<>(mesmoValor.stream()
                    .filter(t -> !veioDaConexao(t) && t.getIgnoredDecidedAt() == null).toList());
            if (doArquivo.isEmpty()) continue;
            List<BankTransaction> daConexao = conexoesLivres(
                    mesmoValor.stream().filter(this::veioDaConexao).toList(),
                    descartadasPorValor.getOrDefault(grupo.getKey(), List.of()));

            for (BankTransaction conector : daConexao) {
                BankTransaction par = null;
                for (BankTransaction arquivo : doArquivo) {
                    if (podemSerOMesmo(conector, arquivo)) {
                        par = arquivo;
                        break;
                    }
                }
                // um lado só pode ser pareado uma vez: sem isto, três linhas de
                // R$ 12 no mesmo dia gerariam pares cruzados e marcariam demais
                if (par == null) continue;
                doArquivo.remove(par);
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

    private boolean veioDaConexao(BankTransaction tx) {
        return tx.importSource() == BankTransaction.ImportSource.CONNECTION;
    }

    /**
     * As linhas da conexão que ainda não descartaram ninguém.
     *
     * <p>A marca fica só no lado do arquivo, e sem esta conta a conexão voltava
     * livre na passada seguinte: dois cafés iguais em dias seguidos, um só na
     * conexão, e a segunda passada descartava o que era de verdade.
     *
     * <p>Cada cópia descartada gasta UMA linha da conexão, a de data mais
     * próxima. Quando duas disputam a mesma, a que já estava lá cede o lugar se
     * tiver outra: com o arquivo sempre um dia atrasado, escolher só pela
     * proximidade deixaria livre uma conexão que já foi usada.
     */
    private List<BankTransaction> conexoesLivres(List<BankTransaction> daConexao,
                                                 List<BankTransaction> descartadas) {
        if (daConexao.isEmpty() || descartadas.isEmpty()) return daConexao;
        Map<BankTransaction, BankTransaction> gastaPor = new IdentityHashMap<>();
        for (BankTransaction descartada : descartadas) {
            gastar(descartada, daConexao, gastaPor, Collections.newSetFromMap(new IdentityHashMap<>()));
        }
        return daConexao.stream().filter(c -> !gastaPor.containsKey(c)).toList();
    }

    /** @param vistas conexões já tentadas nesta busca, para ela sempre terminar */
    private boolean gastar(BankTransaction descartada, List<BankTransaction> daConexao,
                           Map<BankTransaction, BankTransaction> gastaPor, Set<BankTransaction> vistas) {
        List<BankTransaction> possiveis = daConexao.stream()
                .filter(c -> podemSerOMesmo(c, descartada))
                .sorted(Comparator.comparingLong(c -> diasEntre(c, descartada)))
                .toList();
        for (BankTransaction conector : possiveis) {
            if (!vistas.add(conector)) continue;
            BankTransaction ocupante = gastaPor.get(conector);
            if (ocupante == null || gastar(ocupante, daConexao, gastaPor, vistas)) {
                gastaPor.put(conector, descartada);
                return true;
            }
        }
        return false;
    }

    /** O valor já é o mesmo; faltam a conta, a data e a descrição. */
    private boolean podemSerOMesmo(BankTransaction conector, BankTransaction arquivo) {
        boolean contasDiferentes = conector.getAccountId() != null && arquivo.getAccountId() != null
                && !conector.getAccountId().equals(arquivo.getAccountId());
        return !contasDiferentes
                && diasEntre(conector, arquivo) <= JANELA_DIAS
                && falamDoMesmo(conector, arquivo);
    }

    private static long diasEntre(BankTransaction a, BankTransaction b) {
        return Math.abs(ChronoUnit.DAYS.between(a.getDate().toLocalDate(), b.getDate().toLocalDate()));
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
     * <p>O critério é <b>duas palavras de três letras ou mais em comum, e ao
     * menos uma fora de {@link #PALAVRAS_GENERICAS}</b>: "Pix enviado" para duas
     * pessoas já soma duas palavras, e são dois pagamentos. As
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
        boolean identifica = false;
        for (String token : tokens(b.getDescription())) {
            if (!tokensA.contains(token)) continue;
            comuns++;
            identifica |= !PALAVRAS_GENERICAS.contains(token);
        }
        return identifica && comuns >= MIN_PALAVRAS_EM_COMUM;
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
     * @param kept      id do lado que fica (o que veio da conexão)
     * @param ignoredId id do lado marcado (o que não veio da conexão)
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
