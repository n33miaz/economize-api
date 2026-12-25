package br.com.economize.service;

import br.com.economize.config.StatementImportProperties;
import br.com.economize.exception.PayloadTooLargeException;
import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.Category;
import br.com.economize.model.StatementUpload;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.CategoryRepository;
import br.com.economize.dto.statement.ImportSourceResponse;
import br.com.economize.repository.StatementUploadRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.service.event.DomainEventPublisher;
import br.com.economize.service.event.StatementImportedEvent;
import br.com.economize.service.recurrence.MerchantKeyExtractor;
import br.com.economize.service.statement.category.AiCategorySuggester;
import br.com.economize.service.statement.category.CategorizationEngine;
import br.com.economize.service.statement.category.DescriptionNormalizer;
import br.com.economize.model.ConnectorAccount;
import br.com.economize.service.statement.parser.ParsedTransaction;
import br.com.economize.service.statement.parser.StatementBalance;
import br.com.economize.service.statement.parser.StatementFormat;
import br.com.economize.service.statement.parser.StatementParserFactory;
import br.com.economize.service.statement.parser.StatementParserStrategy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BankStatementService {

    // sugestão de IA nunca supera regra ou keyword — entra com a menor confiança
    private static final BigDecimal CONF_AI = new BigDecimal("0.50");

    private static final int DESCRIPTION_MAX = 255;

    /**
     * Meia-janela (em dias) para parear retroativamente as duas pernas de um
     * pagamento de fatura. O débito sai da conta corrente no vencimento e o
     * crédito é registrado no cartão no mesmo dia ou logo depois; cinco dias
     * cobrem fim de semana, feriado e a compensação mais lenta que se vê na
     * prática. O teto importa mais do que o piso: a fatura seguinte está a ~30
     * dias, então esta janela não alcança o pagamento de outro mês nem quando os
     * dois têm exatamente o mesmo valor.
     */
    private static final int INTERNAL_MATCH_WINDOW_DAYS = 5;

    /**
     * Ids por UPDATE no carimbo retroativo de origem. 500 é conservador de
     * propósito: fica ordens de grandeza abaixo do teto de 65535 parâmetros do
     * protocolo do Postgres, mantém o plano da consulta reaproveitável e ainda
     * assim resolve um backfill de dois anos (~5 mil linhas) em uma dezena de
     * idas ao banco.
     */
    private static final int BACKFILL_CHUNK = 500;

    /**
     * Rótulo de quem não tem nome de banco para mostrar. Era o nome de TODO
     * upload de conector; ficou só como recurso, para a conexão cujo provedor
     * não informou a instituição.
     */
    public static final String FALLBACK_CONNECTOR_SOURCE = "Meu Pluggy";

    private final BankTransactionRepository bankTransactionRepository;
    private final StatementUploadRepository statementUploadRepository;
    private final UserRepository userRepository;
    private final StatementParserFactory parserFactory;
    private final CategorizationEngine categorizationEngine;
    private final CategoryRepository categoryRepository;
    private final StatementImportWriter importWriter;
    // Resolve a origem opcional do upload — e recusa conta de outra pessoa
    private final ConnectorAccountService accountService;
    private final DomainEventPublisher eventPublisher;
    // ObjectProvider e não injeção direta: desde o EC-107 o bean existe sempre
    // (a decisão de usar IA passou a ser POR USUÁRIO, não mais por ambiente),
    // mas a indireção segura o acoplamento fraco e mantém de pé os testes que
    // montam este serviço sem o módulo de IA
    private final ObjectProvider<AiCategorySuggester> aiSuggester;
    // tetos do arquivo (tamanho, linhas): ver StatementImportProperties
    private final StatementImportProperties limits;

    public Mono<ImportResult> processFile(String email, FilePart filePart) {
        return processFile(email, filePart, null);
    }

    /**
     * Upload de arquivo, opcionalmente carimbando a ORIGEM de todas as linhas.
     *
     * <p>Sem {@code accountId} o comportamento é o de sempre (origem nula), que
     * e o que o APK publicado espera. Com ele, cada lancamento do arquivo passa
     * a saber de qual conta veio — e o Extrato consegue separar duas contas
     * correntes e um cartao, em vez de amontoar tudo numa lista so.
     *
     * <p>A conta e resolvida ANTES de ler o arquivo: id de outra pessoa responde
     * 404 sem que nada seja importado, e nao depois de meio extrato ja estar
     * gravado sem dono.
     */
    public Mono<ImportResult> processFile(String email, FilePart filePart, UUID accountId) {
        return Mono.fromCallable(() -> userRepository.findByEmail(email)
                        .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado")))
                .subscribeOn(Schedulers.boundedElastic())
                // O join COM teto conta os bytes enquanto junta e, ao passar do
                // limite, aborta e libera os buffers já recebidos — o arquivo
                // gigante nunca chega inteiro ao heap. O multipart já corta antes
                // (spring.webflux.multipart.max-disk-usage-per-part); esta é a
                // segunda trava, que não depende de configuração externa.
                .flatMap(user -> DataBufferUtils.join(filePart.content(), maxUploadBytes())
                        .onErrorMap(DataBufferLimitException.class, ex -> tooLarge())
                        .map(buffer -> {
                            byte[] bytes = new byte[buffer.readableByteCount()];
                            buffer.read(bytes);
                            DataBufferUtils.release(buffer);
                            return bytes;
                        })
                        .flatMap(bytes -> processBytes(user, filePart.filename(), bytes, accountId)));
    }

    private int maxUploadBytes() {
        // DataBufferUtils.join conta em int; teto acima de 2 GB não faz sentido aqui
        return (int) Math.min(Integer.MAX_VALUE, limits.getMaxUploadSize().toBytes());
    }

    private PayloadTooLargeException tooLarge() {
        return PayloadTooLargeException.forLimit(limits.getMaxUploadSize());
    }

    /**
     * Atribui uma origem a um upload JÁ importado.
     *
     * <p>O caso concreto: o extrato foi enviado antes de a conta existir, e as
     * linhas ficaram sem dono. Reimportar não resolve — o arquivo é idempotente
     * por hash e a segunda tentativa não grava nada. As linhas que já têm
     * origem continuam intocadas, pela mesma regra do carimbo do conector:
     * decisão tomada não se sobrescreve.
     *
     * @return quantas linhas passaram a ter origem
     */
    @Transactional
    public int assignUploadAccount(String email, UUID uploadId, UUID accountId) {
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado"));
        // dono como FILTRO nos dois lados: upload e conta de outra pessoa
        // respondem igual a inexistentes
        statementUploadRepository.findByIdAndUserId(uploadId, user.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Importação não encontrada"));
        UUID origem = accountService.requireOwned(accountId, user.getId()).getId();
        int carimbadas = bankTransactionRepository.assignAccountToUpload(user.getId(), origem, uploadId);
        log.info("Origem atribuída a {} lançamento(s) da importação {}", carimbadas, uploadId);
        return carimbadas;
    }

    private Mono<ImportResult> processBytes(User user, String fileName, byte[] bytes, UUID accountId) {
        return Mono.fromCallable(() -> {
            StatementFormat format = StatementFormat.fromFilename(fileName);
            // dono como FILTRO: conta alheia responde 404 igual a inexistente
            UUID origem = accountId == null
                    ? null
                    : accountService.requireOwned(accountId, user.getId()).getId();
            String hash = sha256(bytes);
            return statementUploadRepository.findByUserIdAndFileHash(user.getId(), hash)
                    .map(existing -> duplicatedResult(user, existing, format))
                    .orElseGet(() -> importFresh(user, fileName, bytes, format, hash, origem));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    // reimport do mesmo arquivo devolve o estado real da importação original,
    // inclusive quantas transações dela ainda aguardam revisão
    private ImportResult duplicatedResult(User user, StatementUpload existing, StatementFormat format) {
        List<BankTransaction> txs = bankTransactionRepository
                .findAllByUserIdAndUploadIdOrderByDateDesc(user.getId(), existing.getId());
        int suggested = 0;
        int uncategorized = 0;
        for (BankTransaction tx : txs) {
            if (tx.getReviewStatus() == BankTransaction.ReviewStatus.SUGGESTED) suggested++;
            if (tx.getReviewStatus() == BankTransaction.ReviewStatus.UNCATEGORIZED) uncategorized++;
        }
        return new ImportResult(existing.getId(), existing.getTransactionsImported(),
                suggested, uncategorized, 0, true, format.name());
    }

    private ImportResult importFresh(User user, String fileName, byte[] bytes, StatementFormat format,
                                     String hash, UUID accountId) {
        StatementParserStrategy parser = parserFactory.resolve(format);
        List<ParsedTransaction> parsed = parser.parse(new ByteArrayInputStream(bytes));
        if (parsed.isEmpty()) {
            throw new IllegalArgumentException("Nenhuma transação encontrada no arquivo");
        }
        // Teto de lançamentos ANTES da categorização e da gravação, que é onde o
        // custo por linha se multiplica (regras, IA, banco). Recusa em vez de
        // cortar: importar só o começo gravaria o hash e o reenvio do arquivo
        // inteiro passaria a responder "já importado" com dados faltando.
        if (parsed.size() > limits.getMaxRows()) {
            throw new IllegalArgumentException("O arquivo tem mais de " + limits.getMaxRows()
                    + " lançamentos. Exporte um período menor do extrato.");
        }
        if (accountId != null) {
            // a origem viaja com a linha ate a gravacao, do mesmo jeito que no
            // sync do conector (EC-113): depois dela ninguem mais saberia dizer
            // de qual conta a transacao veio. A linha e imutavel, entao a
            // origem entra numa COPIA — ver o toBuilder em ParsedTransaction
            parsed = parsed.stream()
                    .map(tx -> tx.toBuilder().accountId(accountId).build())
                    .toList();
            guardarSaldoDeclarado(user, accountId, parser, bytes);
        }
        // arquivo é sempre UMA fonte só: um grupo, um upload, o hash do conteúdo
        UploadSource arquivo = new UploadSource(hash, fileName);
        return persist(user, parsed, format, tx -> arquivo, source -> hash);
    }

    /**
     * O arquivo diz quanto tem na conta; até 15/09/2026 o app jogava fora.
     *
     * <p>Com o saldo descartado, todo "saldo" do produto nascia da soma dos
     * lançamentos importados — e soma de movimento não é saldo. O dono viu o
     * estrago em dois lugares no mesmo dia: a Home anunciando R$ 3.021,06 que
     * não existiam em conta nenhuma, e a Perspectiva de saldo projetando que
     * ele fecharia o mês devendo dezenove mil. Ver {@link StatementBalance}.
     *
     * <p>Só vale quando a importação já sabe A QUAL CONTA o arquivo pertence.
     * Sem origem, um saldo solto não teria onde pousar — e grudá-lo na conta
     * errada é pior do que não ter saldo nenhum.
     *
     * <p>Falha aqui não derruba a importação: as transações são o contrato do
     * upload, o saldo é um bônus do formato.
     */
    private void guardarSaldoDeclarado(User user, UUID accountId, StatementParserStrategy parser, byte[] bytes) {
        try {
            StatementBalance saldo = parser.parseBalance(new ByteArrayInputStream(bytes));
            if (saldo == null) return;
            ConnectorAccount conta = accountService.requireOwned(accountId, user.getId());
            accountService.recordStatementBalance(conta, saldo.amount(), saldo.asOf());
        } catch (RuntimeException e) {
            log.warn("Não deu para guardar o saldo declarado no arquivo (conta={}): {}",
                    accountId, e.toString());
        }
    }

    /**
     * Entrada dos conectores (Meu Pluggy): mesmas garantias do upload — motor de
     * categorização, dedup por id externo e reconciliação entre fontes. O hash
     * sintético único registra cada sincronização no histórico de uploads.
     */
    public ImportResult importFromConnector(User user, String sourceName, StatementFormat format,
                                            List<ParsedTransaction> parsed) {
        if (parsed.isEmpty()) {
            return new ImportResult(null, 0, 0, 0, 0, false, format.name());
        }
        UploadSource unica = new UploadSource(sourceName, sourceName);
        return persist(user, parsed, format, tx -> unica, this::syntheticHash);
    }

    /**
     * Sincronização com MAIS DE UMA conexão: um upload por conexão, cada um com
     * o nome do banco dela. Antes saía um upload só para tudo, e com Inter +
     * Nubank conectados qualquer rótulo único mentiria na lista de fontes.
     *
     * <p><b>Por que não chamar a importação uma vez por conexão.</b> Seria o
     * caminho óbvio, e quebraria duas coisas em silêncio. A reconciliação
     * enxergaria como "já existente" o que a conexão anterior acabou de gravar:
     * duas compras de mesmo dia e mesmo valor em bancos diferentes passariam a
     * ser tratadas como duplicata e uma delas sumiria. E o pagamento de fatura
     * (débito num banco, crédito no cartão de outro) deixaria de se parear
     * dentro do lote, mandando o crédito procurar no histórico um débito que
     * não é o dele. Por isso a decisão do que entra continua sendo tomada UMA
     * vez, sobre a sincronização inteira e na mesma ordem de sempre; só a
     * GRAVAÇÃO é repartida por conexão.
     *
     * <p>{@code sourceByAccount} diz a qual conexão cada conta de origem
     * pertence. Linha cuja conta não está no mapa cai na fonte genérica.
     */
    public ImportResult importFromConnector(User user, StatementFormat format,
                                            List<ParsedTransaction> parsed,
                                            Map<UUID, UploadSource> sourceByAccount) {
        if (parsed.isEmpty()) {
            return new ImportResult(null, 0, 0, 0, 0, false, format.name());
        }
        UploadSource generica = new UploadSource(FALLBACK_CONNECTOR_SOURCE, FALLBACK_CONNECTOR_SOURCE);
        return persist(user, parsed, format,
                tx -> tx.getAccountId() == null
                        ? generica
                        : sourceByAccount.getOrDefault(tx.getAccountId(), generica),
                this::syntheticHash);
    }

    /** Hash sintético único: cada sincronização vira uma linha nova no histórico. */
    private String syntheticHash(UploadSource source) {
        return sha256((source.name() + "|" + UUID.randomUUID())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private ImportResult persist(User user, List<ParsedTransaction> parsed, StatementFormat format,
                                 Function<ParsedTransaction, UploadSource> sourceOf,
                                 Function<UploadSource, String> hashOf) {
        List<BankTransaction> existing = existingInWindow(user, parsed);
        // os ids já conhecidos saem da mesma leitura da janela: perguntar ao banco
        // uma vez por transação custava ~1 minuto num backfill de dois anos
        // indexado pelo id externo (unique por usuário): além de responder "já
        // conheço?", é por ele que a origem alcança a linha que a dedupe pulou
        Map<String, BankTransaction> knownById = new java.util.HashMap<>();
        for (BankTransaction tx : existing) {
            if (tx.getTransactionId() != null) knownById.put(tx.getTransactionId(), tx);
        }
        ReconciliationLedger ledger = new ReconciliationLedger(existing);
        // linhas já gravadas que ganham a origem desta importação (EC-113)
        Map<UUID, UUID> accountBackfill = new java.util.LinkedHashMap<>();
        // As datas em que esta importação MEXE: o que entra e o que muda de
        // origem. É o recorte que a faxina vai ler (ver HygieneWindow) — linha
        // reconhecida e descartada não entra, senão reimportar dois anos de
        // extrato por causa de uma linha nova devolveria a faxina ao extrato
        // inteiro
        List<OffsetDateTime> datasTocadas = new ArrayList<>();

        // 1º passe: o que já existe pelo id externo sai da frente, mas consome o
        // crédito da PRÓPRIA linha no ledger — senão uma transação nova de mesmo
        // dia e valor herdaria esse crédito e seria descartada no lugar dela
        List<Candidate> candidates = new ArrayList<>();
        Set<String> seenInFile = new HashSet<>();
        // pernas internas que a dedupe descartou: a linha equivalente já está no
        // banco, possivelmente gravada quando o cartão ainda nem estava
        // conectado — e sem esta lista o "pular duplicata" viraria "nunca
        // corrigir a marca" (ver reconcileInternalLegs)
        List<Candidate> skippedInternal = new ArrayList<>();
        for (ParsedTransaction tx : parsed) {
            String normalized = DescriptionNormalizer.normalize(tx.getDescription());
            // id repetido dentro do próprio arquivo violaria unique_transaction_per_user
            if (tx.getExternalId() != null && !seenInFile.add(tx.getExternalId())) continue;
            BankTransaction known = knownById.get(tx.getExternalId());
            if (known != null) {
                ledger.consume(known);
                if (tx.isInternalTransfer()) skippedInternal.add(new Candidate(tx, normalized));
                // A origem chega junto com a linha nova, mas a linha nova é
                // descartada — a que ficou é a mesma transação e precisa herdá-la.
                // Só pelo ID EXTERNO, que é prova de identidade: os níveis por
                // dia+valor da reconciliação são pareamento plausível, e atribuir
                // por eles poderia carimbar uma compra de cartão numa linha que
                // veio do extrato da conta corrente.
                if (tx.getAccountId() != null && known.getAccountId() == null && known.getId() != null) {
                    accountBackfill.put(known.getId(), tx.getAccountId());
                    // ganhar conta de origem muda de que lado a linha fica na
                    // varredura de duplicatas: ela conta como alterada
                    datasTocadas.add(known.getDate());
                }
                continue;
            }
            candidates.add(new Candidate(tx, normalized));
        }

        // 2º passe: casamento exato (dia+valor+descrição normalizada) antes de
        // qualquer aproximação. Fazer os dois níveis no mesmo passe deixava a
        // primeira linha do arquivo consumir o crédito de uma transação diferente
        // e descartar um lançamento legítimo, enquanto a duplicata real entrava.
        List<Candidate> unmatched = new ArrayList<>();
        int reconciled = 0;
        for (Candidate c : candidates) {
            if (ledger.consumeExact(c.tx().getDate(), c.tx().getAmount(), c.normalized(),
                    c.tx().getAccountId())) {
                reconciled++;
                if (c.tx().isInternalTransfer()) skippedInternal.add(c);
            } else {
                unmatched.add(c);
            }
        }

        // 3º passe: o mesmo lançamento descrito de outro jeito por outro formato,
        // nunca entre duas contas conhecidas e diferentes
        List<Candidate> fresh = new ArrayList<>();
        for (Candidate c : unmatched) {
            if (ledger.consumeAny(c.tx().getDate(), c.tx().getAmount(), c.tx().getAccountId())) {
                reconciled++;
                if (c.tx().isInternalTransfer()) skippedInternal.add(c);
            } else {
                fresh.add(c);
            }
        }

        // categorizar só o que de fato entra: rodar antes da reconciliação inflava
        // o contador de acertos das regras com transações descartadas
        CategorizationEngine.Context ctx = categorizationEngine.contextFor(user.getId());
        List<BankTransaction> toSave = new ArrayList<>();
        // Um grupo por fonte, na ordem em que cada uma aparece no lote. Toda
        // fonte LIDA ganha grupo, mesmo sem lançamento novo: o upload vazio é o
        // que registra "esta conexão foi sincronizada" no histórico.
        Map<UploadSource, List<BankTransaction>> bySource = new java.util.LinkedHashMap<>();
        for (ParsedTransaction tx : parsed) {
            bySource.computeIfAbsent(sourceOf.apply(tx), k -> new ArrayList<>());
        }
        // Acertos de regra POR FONTE: cada fonte leva para a gravação só os
        // acertos das linhas dela. Até 12/11/2026 os acertos do lote inteiro
        // iam com a primeira fonte que gravasse — se a outra falhasse, os
        // acertos das linhas que não entraram já estavam salvos, e a nova
        // tentativa os somava de novo (métrica inflada a cada tentativa)
        Map<UploadSource, Map<UUID, Integer>> hitsBySource = new java.util.HashMap<>();
        for (Candidate candidate : fresh) {
            ParsedTransaction tx = candidate.tx();
            CategorizationEngine.Result result = categorizationEngine.categorize(
                    ctx, tx.getDescription(), tx.getType(), tx.isInternalTransfer());
            BankTransaction entity = BankTransaction.builder()
                    .user(user)
                    .transactionId(tx.getExternalId())
                    .type(tx.getType())
                    .amount(tx.getAmount())
                    .description(truncate(tx.getDescription()))
                    .date(tx.getDate())
                    .categoryId(result.resolved() ? result.category().getId() : null)
                    .category(result.resolved() ? TransactionReviewService.legacyKey(result.category()) : null)
                    .reviewStatus(result.resolved()
                            ? BankTransaction.ReviewStatus.SUGGESTED
                            : BankTransaction.ReviewStatus.UNCATEGORIZED)
                    .categorizedBy(result.by())
                    .confidence(result.confidence())
                    .normalizedDescription(result.normalizedDescription())
                    // quem importou já sabia se a linha é perna de movimentação
                    // entre contas do titular (EC-106); daqui para frente
                    // ninguém mais teria como descobrir
                    .internalTransfer(tx.isInternalTransfer())
                    // devolução dentro de cartão de crédito chega fora das
                    // somas: crédito em cartão nunca é receita, e só o conector
                    // sabe que a conta é um cartão
                    .refunded(tx.isRefunded())
                    // ... e o mesmo vale para a ORIGEM (EC-113): só o conector
                    // sabe de qual conta puxou. Nulo no upload manual de arquivo,
                    // que não tem conta de provedor.
                    .accountId(tx.getAccountId())
                    .originalAmount(tx.getOriginalAmount())
                    .originalCurrency(tx.getOriginalCurrency())
                    .build();
            toSave.add(entity);
            datasTocadas.add(entity.getDate());
            UploadSource fonte = sourceOf.apply(tx);
            bySource.get(fonte).add(entity);
            if (result.matchedRule() != null) {
                hitsBySource.computeIfAbsent(fonte, k -> new java.util.LinkedHashMap<>())
                        .merge(result.matchedRule().getId(), 1, Integer::sum);
            }
        }

        applyAiSuggestions(user, toSave);

        int suggested = 0;
        int uncategorized = 0;
        // A procedência é gravada AQUI porque aqui é a única hora em que ela é
        // certa: o formato do upload diz se a linha veio do conector ou de um
        // arquivo, e nada que aconteça depois (atribuir conta, reconciliar,
        // recategorizar) pode mudar como ela entrou. Ver V41.
        BankTransaction.ImportSource procedencia = format == StatementFormat.PLUGGY
                ? BankTransaction.ImportSource.CONNECTION
                : BankTransaction.ImportSource.FILE;
        for (BankTransaction tx : toSave) {
            tx.setImportSourceStored(procedencia);
            if (tx.getReviewStatus() == BankTransaction.ReviewStatus.SUGGESTED) suggested++;
            if (tx.getReviewStatus() == BankTransaction.ReviewStatus.UNCATEGORIZED) uncategorized++;
        }

        // upload + transações + hits das regras num único commit (EC-075), UM
        // COMMIT POR FONTE: qualquer falha desfaz o conjunto daquela fonte —
        // inclusive os acertos das regras que decidiram as linhas dela — e ela
        // continua reimportável.
        //
        // Falha parcial (uma conexão grava, a outra não): o que gravou FICA
        // gravado e as demais ainda são tentadas — desfazer o Inter porque o
        // Nubank falhou jogaria fora trabalho bom. Mas a chamada termina em
        // erro, com a conexão que falhou dita no log: responder 200 esconderia
        // o buraco. A próxima sincronização reconhece pelo id externo o que já
        // entrou e importa só o que faltou.
        List<StatementUpload> uploads = new ArrayList<>();
        RuntimeException failure = null;
        List<String> failedSources = new ArrayList<>();
        for (Map.Entry<UploadSource, List<BankTransaction>> group : bySource.entrySet()) {
            UploadSource source = group.getKey();
            try {
                StatementUpload upload = importWriter.write(
                        StatementUpload.builder()
                                .user(user)
                                .fileHash(hashOf.apply(source))
                                .fileName(source.name())
                                .format(format.name())
                                .transactionsImported(group.getValue().size())
                                .build(),
                        group.getValue(),
                        hitsBySource.getOrDefault(source, Map.of()).entrySet().stream()
                                .map(e -> new StatementImportWriter.RuleHits(e.getKey(), e.getValue()))
                                .toList());
                uploads.add(upload);
            } catch (RuntimeException e) {
                failedSources.add(source.name());
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
        if (failure != null) {
            // Sem as passadas de remarcação abaixo, de propósito: elas olham o
            // lote inteiro como se tivesse entrado, e parte dele não entrou. A
            // próxima sincronização refaz as duas com o quadro completo.
            if (bySource.size() > 1) {
                log.error("Importação parcial ({}): {} de {} fonte(s) gravada(s); falharam: {}. "
                                + "A próxima sincronização importa o que faltou. user={}",
                        format, uploads.size(), bySource.size(), failedSources, user.getId());
            }
            throw failure;
        }

        reconcileInternalLegs(user, parsed, existing, skippedInternal);
        backfillAccountOrigin(user, accountBackfill);

        log.info("Importadas {} novas transações ({}) em {} upload(s): {} sugeridas, {} sem categoria, "
                        + "{} reconciliadas, user={}",
                toSave.size(), format, uploads.size(), suggested, uncategorized, reconciled, user.getId());
        // uploadId preserva o contrato publicado e aponta o que mais trouxe
        // novidade; uploadIds reúne cada fonte com lançamento novo para a
        // revisão multi-banco.
        StatementUpload principal = uploads.get(0);
        for (StatementUpload upload : uploads) {
            if (upload.getTransactionsImported() > principal.getTransactionsImported()) principal = upload;
        }
        // UM evento por importação, e só quando tudo gravou: quem escuta agenda
        // a faxina do usuário, então um evento por banco dispararia N faxinas
        // concorrentes sobre os mesmos lançamentos. Em falha parcial não sai
        // nenhum — a próxima sincronização publica.
        //
        // O evento leva o intervalo de datas do LOTE INTEIRO (todas as fontes):
        // a faxina lê só essa janela, e o uploadId é só o do upload principal.
        datasTocadas.removeIf(java.util.Objects::isNull);
        OffsetDateTime maisAntiga = datasTocadas.isEmpty() ? null : java.util.Collections.min(datasTocadas);
        OffsetDateTime maisNova = datasTocadas.isEmpty() ? null : java.util.Collections.max(datasTocadas);
        eventPublisher.publish(new StatementImportedEvent(user.getId(), format, toSave.size(), principal.getId(),
                maisAntiga, maisNova));
        List<UUID> uploadIds = uploads.stream()
                .filter(upload -> upload.getTransactionsImported() > 0)
                .map(StatementUpload::getId)
                .toList();
        return new ImportResult(principal.getId(), toSave.size(), suggested, uncategorized, reconciled, false,
                format.name(), uploadIds);
    }

    /**
     * Carimba a origem (EC-113) nas linhas que a dedupe descartou.
     *
     * <p>A dimensão de conta nasceu depois do histórico, então o extrato já
     * sincronizado está todo sem origem — e é justamente ele que a dedupe por id
     * externo descarta em toda sincronização seguinte. Sem esta passada,
     * "pular duplicata" significaria "o que já foi importado nunca terá origem",
     * a fatura do usuário abriria vazia e só voltaria a encher meses depois. É o
     * mesmo raciocínio da promoção de perna interna, com a diferença de que aqui
     * o pareamento exige o id externo: identidade provada, não plausível.
     *
     * <p>Nunca sobrescreve origem já existente (a condição vive na própria
     * consulta) e vai EM LOTES: a primeira sync depois do deploy é o pior caso
     * por construção — todo o extrato já importado do usuário é duplicata pelo id
     * externo e cai aqui de uma vez. Um único UPDATE ... IN (...) com milhares de
     * ids vira uma consulta com milhares de parâmetros, que o Postgres recusa
     * acima de 65535 e que, bem antes disso, já estoura o cache de plano e o
     * limite de tamanho de statement do driver.
     */
    private void backfillAccountOrigin(User user, Map<UUID, UUID> accountBackfill) {
        if (accountBackfill.isEmpty()) return;
        Map<UUID, List<UUID>> byAccount = new java.util.LinkedHashMap<>();
        accountBackfill.forEach((txId, accountId) ->
                byAccount.computeIfAbsent(accountId, k -> new ArrayList<>()).add(txId));
        int marked = 0;
        for (Map.Entry<UUID, List<UUID>> entry : byAccount.entrySet()) {
            List<UUID> ids = entry.getValue();
            for (int from = 0; from < ids.size(); from += BACKFILL_CHUNK) {
                List<UUID> chunk = ids.subList(from, Math.min(from + BACKFILL_CHUNK, ids.size()));
                marked += bankTransactionRepository.assignAccount(user.getId(), entry.getKey(), chunk);
            }
        }
        if (marked > 0) {
            log.info("Origem carimbada em {} lançamento(s) já existentes, user={}",
                    marked, user.getId());
        }
    }

    /**
     * Estende a marca de perna interna (EC-106) para linhas que JÁ ESTAVAM no
     * banco.
     *
     * <p>
     * A marca é decidida na importação, com um contexto que só existe ali (o
     * tipo da conta de origem no agregador). O problema é que a ordem em que o
     * usuário conecta as coisas quase nunca é a ideal: o extrato OFX da conta
     * corrente entra primeiro e o pagamento da fatura é gravado como despesa
     * comum; o cartão só é conectado semanas depois. Quando a contrapartida
     * enfim aparece, aquele débito antigo continuaria contado como despesa para
     * sempre — e a mesma compra ficaria no relatório duas vezes. Dois caminhos
     * corrigem isso, e nenhum deles inventa marca nova:
     *
     * <ol>
     * <li><b>Promoção do que a dedupe pulou.</b> A linha veio nesta sync já
     * marcada, mas foi descartada como duplicata — a que está no banco é a mesma
     * e precisa herdar a marca. Sem isto, "pular duplicata" significaria "nunca
     * mais corrigir".</li>
     * <li><b>Pareamento retroativo.</b> Para cada crédito de cartão desta sync
     * que NÃO encontrou o débito correspondente no próprio lote, procura-se no
     * banco um débito que ainda esteja sem marca.</li>
     * </ol>
     *
     * <p>
     * O pareamento é deliberadamente estreito, porque marcar errado APAGA uma
     * despesa real: valor exato com sinal, âncora "fatura" na descrição (o mesmo
     * sinal curado pelo {@link MerchantKeyExtractor}) e no máximo UM débito por
     * crédito. É pareamento, não transmissão em massa: dez débitos de "fatura"
     * de R$ 500 continuam despesa se só houver um crédito de R$ 500.
     */
    private void reconcileInternalLegs(User user, List<ParsedTransaction> parsed,
                                       List<BankTransaction> existing, List<Candidate> skippedInternal) {
        // upload de arquivo nunca traz perna interna (só conector sabe disso):
        // para ele o método inteiro custa uma varredura da lista e mais nada
        if (skippedInternal.isEmpty() && parsed.stream().noneMatch(ParsedTransaction::isInternalTransfer)) {
            return;
        }

        // um id só pode ser pareado uma vez, venha de qual caminho vier
        Set<UUID> toMark = new LinkedHashSet<>();
        promoteSkippedInternalLegs(existing, skippedInternal, toMark);
        pairLeftoverCardCredits(user, parsed, toMark);
        if (toMark.isEmpty()) return;

        bankTransactionRepository.markAsInternalTransfer(user.getId(), toMark);
        // as entidades já lidas continuam vivas neste passe: mantê-las coerentes
        // evita que uma segunda passada as considere candidatas de novo
        existing.stream().filter(tx -> toMark.contains(tx.getId()))
                .forEach(tx -> tx.setInternalTransfer(true));
        log.info("Movimentação entre contas do titular: {} lançamento(s) já existentes remarcados, user={}",
                toMark.size(), user.getId());
    }

    /** Caminho (1): a duplicata pulada empresta a marca à linha que ficou. */
    private void promoteSkippedInternalLegs(List<BankTransaction> existing, List<Candidate> skippedInternal,
                                            Set<UUID> toMark) {
        for (Candidate candidate : skippedInternal) {
            existing.stream()
                    .filter(tx -> tx.getId() != null && !tx.isInternalTransfer())
                    .filter(tx -> !toMark.contains(tx.getId()))
                    .filter(tx -> utcDay(tx.getDate()).equals(utcDay(candidate.tx().getDate())))
                    .filter(tx -> tx.getAmount().compareTo(candidate.tx().getAmount()) == 0)
                    // o mesmo id externo é prova; a descrição idêntica é o
                    // segundo melhor sinal; dia+valor é o último recurso
                    .min(Comparator.comparingInt(tx -> promotionRank(tx, candidate)))
                    .ifPresent(tx -> toMark.add(tx.getId()));
        }
    }

    private int promotionRank(BankTransaction existing, Candidate candidate) {
        if (candidate.tx().getExternalId() != null
                && candidate.tx().getExternalId().equals(existing.getTransactionId())) {
            return 0;
        }
        return candidate.normalized().equals(existing.getNormalizedDescription()) ? 1 : 2;
    }

    /** Caminho (2): crédito de cartão sem par no lote procura débito no banco. */
    private void pairLeftoverCardCredits(User user, List<ParsedTransaction> parsed, Set<UUID> toMark) {
        List<ParsedTransaction> cardCredits = new ArrayList<>();
        Map<String, Integer> pairedInBatch = new java.util.HashMap<>();
        for (ParsedTransaction tx : parsed) {
            if (!tx.isInternalTransfer()) continue;
            // dentro do lote, o positivo é a perna do cartão e o negativo é a da
            // conta corrente — ela já foi pareada na importação
            if (tx.getAmount().signum() > 0) {
                cardCredits.add(tx);
            } else if (tx.getAmount().signum() < 0) {
                pairedInBatch.merge(amountKey(tx.getAmount()), 1, Integer::sum);
            }
        }

        for (ParsedTransaction credit : cardCredits) {
            String key = amountKey(credit.getAmount());
            Integer paired = pairedInBatch.get(key);
            if (paired != null && paired > 0) {
                pairedInBatch.put(key, paired - 1);
                continue;
            }
            findRetroactiveCounterpart(user, credit, toMark)
                    .ifPresent(tx -> toMark.add(tx.getId()));
        }
    }

    private java.util.Optional<BankTransaction> findRetroactiveCounterpart(User user, ParsedTransaction credit,
                                                                          Set<UUID> toMark) {
        OffsetDateTime start = credit.getDate().minusDays(INTERNAL_MATCH_WINDOW_DAYS);
        OffsetDateTime end = credit.getDate().plusDays(INTERNAL_MATCH_WINDOW_DAYS);
        return bankTransactionRepository
                .findUnmarkedByAmountInWindow(user.getId(), credit.getAmount().negate(), start, end)
                .stream()
                .filter(tx -> tx.getId() != null && !toMark.contains(tx.getId()))
                .filter(tx -> "fatura".equals(MerchantKeyExtractor.extract(tx.getDescription()).anchor()))
                // o mais próximo do crédito é o par mais plausível
                .min(Comparator.comparingLong(tx -> Math.abs(
                        java.time.Duration.between(credit.getDate(), tx.getDate()).toMillis())));
    }

    private static String amountKey(BigDecimal amount) {
        return amount.abs().stripTrailingZeros().toPlainString();
    }

    /**
     * Tudo que o usuário já tem dentro da janela de datas do arquivo — base do
     * ledger de reconciliação e também dos ids externos já conhecidos.
     */
    private List<BankTransaction> existingInWindow(User user, List<ParsedTransaction> parsed) {
        OffsetDateTime min = null;
        OffsetDateTime max = null;
        for (ParsedTransaction tx : parsed) {
            if (min == null || tx.getDate().isBefore(min)) min = tx.getDate();
            if (max == null || tx.getDate().isAfter(max)) max = tx.getDate();
        }
        // a janela é recortada no MESMO fuso da chave do ledger (UTC); derivar o
        // dia no offset da data parseada deslocava a janela quando a data não
        // vinha em UTC e nada reconciliava
        return bankTransactionRepository
                .findAllByUserIdAndDateGreaterThanEqualAndDateLessThanOrderByDateDesc(
                        user.getId(),
                        utcDay(min).atStartOfDay().atOffset(java.time.ZoneOffset.UTC),
                        utcDay(max).plusDays(1).atStartOfDay().atOffset(java.time.ZoneOffset.UTC));
    }

    /** Transação do arquivo com a descrição já normalizada uma única vez. */
    private record Candidate(ParsedTransaction tx, String normalized) {
    }

    /**
     * Ledger de reconciliação entre fontes: guarda as transações que já existem
     * para cada trinca (dia, valor, descrição normalizada) dentro da janela do
     * arquivo — e um segundo nível só (dia, valor) para o mesmo lançamento
     * descrito de forma diferente por formatos distintos (o OFX do Inter tem
     * "Cp :NNN-Fulano" onde o CSV tem "Fulano"). Cada linha é usada uma vez:
     * duas compras idênticas no mesmo dia continuam sendo duas — só o excedente
     * do arquivo é importado. Os dois níveis são consumidos em passes separados
     * (ver {@code persist}): misturados, uma descrição diferente consumia o
     * crédito reservado ao casamento exato de outra transação.
     */
    static class ReconciliationLedger {
        // linhas gravadas que ainda não foram usadas, por dia e valor
        private final Map<String, List<BankTransaction>> available = new java.util.HashMap<>();

        ReconciliationLedger(List<BankTransaction> existing) {
            for (BankTransaction tx : existing) {
                available.computeIfAbsent(dayAmountKey(tx.getDate(), tx.getAmount()), k -> new ArrayList<>())
                        .add(tx);
            }
        }

        /** Casamento forte: mesmo dia, mesmo valor e mesma descrição normalizada. */
        boolean consumeExact(OffsetDateTime date, java.math.BigDecimal amount, String normalizedDescription,
                             UUID accountId) {
            return take(date, amount, accountId, tx -> tx.getNormalizedDescription() != null
                    && !tx.getNormalizedDescription().isBlank()
                    && tx.getNormalizedDescription().equals(normalizedDescription));
        }

        /**
         * Rede: o mesmo lançamento que dois formatos descrevem de jeitos
         * diferentes. Contas conhecidas e diferentes são compras diferentes;
         * sem conta em um dos lados, dia e valor continuam bastando.
         */
        boolean consumeAny(OffsetDateTime date, java.math.BigDecimal amount, UUID accountId) {
            return take(date, amount, accountId, tx -> accountId == null
                    || tx.getAccountId() == null
                    || accountId.equals(tx.getAccountId()));
        }

        /** Tira do ledger a própria linha, já reconhecida pelo id externo. */
        void consume(BankTransaction known) {
            List<BankTransaction> rows = available.get(dayAmountKey(known.getDate(), known.getAmount()));
            if (rows != null) rows.removeIf(tx -> tx == known);
        }

        /** Usa a linha da mesma conta; na falta dela, a sem conta; por último, outra aceita. */
        private boolean take(OffsetDateTime date, java.math.BigDecimal amount, UUID accountId,
                             java.util.function.Predicate<BankTransaction> accepted) {
            List<BankTransaction> rows = available.getOrDefault(dayAmountKey(date, amount), List.of());
            int chosen = -1;
            int chosenRank = Integer.MAX_VALUE;
            for (int i = 0; i < rows.size() && chosenRank > 0; i++) {
                BankTransaction tx = rows.get(i);
                if (!accepted.test(tx)) continue;
                int rank = java.util.Objects.equals(accountId, tx.getAccountId()) ? 0
                        : tx.getAccountId() == null ? 1 : 2;
                if (rank < chosenRank) {
                    chosen = i;
                    chosenRank = rank;
                }
            }
            if (chosen < 0) return false;
            rows.remove(chosen);
            return true;
        }

        private static String dayAmountKey(OffsetDateTime date, java.math.BigDecimal amount) {
            return utcDay(date) + "|" + amount.stripTrailingZeros().toPlainString();
        }
    }

    private static java.time.LocalDate utcDay(OffsetDateTime date) {
        return date.atZoneSameInstant(java.time.ZoneOffset.UTC).toLocalDate();
    }

    /**
     * `bank_transactions.description` é VARCHAR(255) e os parsers passaram a
     * concatenar campos (MEMO+NAME no OFX, Histórico+Descrição no CSV): sem o
     * corte, uma linha comprida derruba o lote inteiro na gravação.
     */
    private static String truncate(String description) {
        if (description == null || description.length() <= DESCRIPTION_MAX) return description;
        return description.substring(0, DESCRIPTION_MAX);
    }

    private void applyAiSuggestions(User user, List<BankTransaction> toSave) {
        AiCategorySuggester suggester = aiSuggester.getIfAvailable();
        if (suggester == null) return;
        List<BankTransaction> unresolved = toSave.stream()
                .filter(tx -> tx.getCategoryId() == null)
                .filter(tx -> tx.getNormalizedDescription() != null && !tx.getNormalizedDescription().isBlank())
                .toList();
        if (unresolved.isEmpty()) return;

        // EC-107: perguntar se existe IA aplicável a esta conta vem ANTES de
        // carregar o catálogo, e a ordem é o ponto. Enquanto o suggester era
        // @ConditionalOnProperty, quem estava com a flag desligada não pagava
        // nada aqui; agora o bean existe sempre, e sem esta guarda toda
        // importação — inclusive a de quem nunca ligou IA — pagaria a consulta
        // do catálogo para descobrir que não havia nada a sugerir.
        if (!suggester.appliesTo(user)) return;

        List<Category> catalog = categoryRepository.findVisibleTo(user.getId()).stream()
                .filter(c -> !c.isArchived())
                .toList();
        List<String> keys = unresolved.stream()
                .map(BankTransaction::getNormalizedDescription)
                .distinct()
                .toList();
        // EC-107: o dono do extrato vai junto — é ele quem decide se a chamada
        // sai na chave própria dele ou na do servidor (ou se não sai)
        Map<String, String> suggestions = suggester.suggest(user, keys, catalog);
        if (suggestions.isEmpty()) return;

        Map<String, Category> bySlug = catalog.stream()
                .collect(Collectors.toMap(Category::getSlug, Function.identity(), (a, b) -> a));
        for (BankTransaction tx : unresolved) {
            Category category = bySlug.get(suggestions.get(tx.getNormalizedDescription()));
            if (category == null) continue;
            tx.setCategoryId(category.getId());
            tx.setCategory(TransactionReviewService.legacyKey(category));
            tx.setReviewStatus(BankTransaction.ReviewStatus.SUGGESTED);
            tx.setCategorizedBy(BankTransaction.CategorizedBy.AI);
            tx.setConfidence(CONF_AI);
        }
    }

    /**
     * Os arquivos que este usuário já importou, do mais novo para o mais velho.
     *
     * <p>EC-195: a listagem de transações devolve só o {@code uploadId}; é esta
     * lista que dá nome e data a ele. Carregada uma vez pelo app e casada em
     * memória, como o mapa de contas — repetir o nome do arquivo em cada uma de
     * 1.682 linhas seria pagar mil vezes pelo mesmo texto.
     */
    @Transactional(readOnly = true)
    public List<ImportSourceResponse> listImportSources(String email) {
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("Usuário não encontrado"));
        return statementUploadRepository.findAllByUserIdOrderByCreatedAtDesc(user.getId()).stream()
                .map(ImportSourceResponse::from)
                .toList();
    }

    public List<BankTransaction> listTransactions(String email) {
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado"));
        return bankTransactionRepository.findAllByUserIdOrderByDateDesc(user.getId());
    }

    private String sha256(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("Falha ao calcular hash", e);
        }
    }

    /**
     * De onde veio um grupo de lançamentos. {@code key} separa os grupos (o id
     * da conexão no provedor); {@code name} é o rótulo que o usuário lê. São
     * dois campos porque duas conexões do MESMO banco (PF e PJ, por exemplo)
     * têm o mesmo nome e continuam sendo importações distintas.
     */
    public record UploadSource(String key, String name) {
    }

    public record ImportResult(UUID uploadId, int transactionsImported, int suggested,
                               int uncategorized, int reconciled, boolean duplicated, String format,
                               List<UUID> uploadIds) {

        /** Mantém os chamadores antigos e associa o upload único à nova lista. */
        public ImportResult(UUID uploadId, int transactionsImported, int suggested,
                            int uncategorized, int reconciled, boolean duplicated, String format) {
            this(uploadId, transactionsImported, suggested, uncategorized, reconciled, duplicated, format,
                    uploadId == null ? List.of() : List.of(uploadId));
        }

        public ImportResult {
            uploadIds = List.copyOf(uploadIds);
        }
    }
}
