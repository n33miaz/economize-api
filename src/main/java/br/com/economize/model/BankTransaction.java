package br.com.economize.model;

import jakarta.persistence.*;
import lombok.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

@Entity
@Table(name = "bank_transactions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class BankTransaction {

    // Ciclo de revisão: o motor sugere ou pede ajuda; só o usuário confirma
    public enum ReviewStatus {SUGGESTED, UNCATEGORIZED, CONFIRMED}

    // Quem decidiu a categoria — pesa na confiança e alimenta métricas do motor
    public enum CategorizedBy {USER_RULE, LEARNED_RULE, KEYWORD, FALLBACK, AI, USER}

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "transaction_id", nullable = false, length = 100)
    private String transactionId;

    @Column(nullable = false, length = 20)
    private String type; // CREDIT, DEBIT

    @Column(nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    /**
     * Quanto a linha valia na moeda da COMPRA, com o mesmo sinal de
     * {@link #amount} (V48). Só a compra em outra moeda tem: {@code amount} é o
     * valor convertido, cada lançamento pela cotação do próprio dia, e é por
     * este aqui que a compra e a devolução dela se reconhecem.
     */
    @Column(name = "original_amount", precision = 19, scale = 4)
    private BigDecimal originalAmount;

    /** Código ISO da moeda de {@link #originalAmount}. */
    @Column(name = "original_currency", length = 3)
    private String originalCurrency;

    @Column(length = 255)
    private String description;

    // Apelido do usuário (EC-094): rótulo de apresentação para esta transação.
    // Nunca substitui description — e nunca alimenta motor nenhum
    @Column(name = "display_alias", length = 80)
    private String displayAlias;

    // Legado (enum como string) — mantido para os relatórios até migrarem ao category_id
    @Column(length = 32)
    private String category;

    @Column(name = "category_id")
    private UUID categoryId;

    @Enumerated(EnumType.STRING)
    @Column(name = "review_status", nullable = false, length = 14)
    private ReviewStatus reviewStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "categorized_by", length = 12)
    private CategorizedBy categorizedBy;

    // 0.00–1.00 — confiança da atribuição automática; NULL quando decidida pelo usuário
    @Column(precision = 3, scale = 2)
    private BigDecimal confidence;

    // Chave de matching cacheada — agrupa "o mesmo estabelecimento" na revisão
    @Column(name = "normalized_description", length = 160)
    private String normalizedDescription;

    @Column(name = "upload_id")
    private UUID uploadId;

    /**
     * Como a linha entrou — gravado na importação (V41), que é a única hora em
     * que o fato é conhecido com certeza.
     *
     * <p>NULO é o histórico sem upload nenhum, anterior ao registro de origem:
     * para ele {@link #importSource()} cai na dedução antiga. O nome do campo
     * carrega o sufixo porque o método público continua se chamando
     * {@code importSource()} e é ele que todo mundo lê.
     */
    @Column(name = "import_source", length = 16)
    @Enumerated(EnumType.STRING)
    private ImportSource importSourceStored;

    /**
     * Origem do lançamento (EC-113): qual conta bancária ou cartão de crédito do
     * usuário trouxe esta linha. Como {@code internalTransfer}, o fato só é
     * conhecido na IMPORTAÇÃO — o conector sabe de qual conta puxou; depois de
     * gravada, a linha guardaria apenas type/amount/description e a origem seria
     * irrecuperável.
     *
     * <p>NULO significa "origem não informada", e é o valor CORRETO em dois
     * casos permanentes: o histórico anterior à V16 (não há o que backfillar) e
     * o upload manual de arquivo, que não tem conta de provedor nenhuma. Quem lê
     * nunca deve tratar nulo como erro.
     */
    @Column(name = "account_id")
    private UUID accountId;

    /**
     * Perna de movimentação entre contas do próprio titular (EC-106) — hoje o
     * pagamento de fatura de cartão, dos dois lados. Não é receita nem despesa:
     * o dinheiro só troca de bolso. O sinal e o {@code type} continuam corretos
     * (o saldo fecha); a marca serve para tirar a linha das SOMAS de
     * receita/despesa e para a série de recorrência nascer INTERNAL.
     */
    @Column(name = "internal_transfer", nullable = false)
    private boolean internalTransfer;

    /**
     * Transferência entre pessoas da MESMA casa (V28): o Pix do marido para a
     * esposa, a mesada, o rateio da conta de luz.
     *
     * <p>Diferente de {@link #internalTransfer} de propósito, porque a resposta
     * depende de quem pergunta. Para a esposa, aquele dinheiro entrou na conta
     * dela e É receita — a análise pessoal dela continua mostrando. Para a CASA
     * não é: renda da casa é o que entra de fora, e o que circula entre os dois
     * já foi contado quando entrou. Só as consultas da casa filtram esta marca.
     */
    @Column(name = "family_transfer", nullable = false)
    private boolean familyTransfer;

    /**
     * A linha não deveria existir — quase sempre a mesma transação que entrou
     * pela conexão bancária E por um arquivo importado (V26).
     *
     * <p>Não confundir com {@link #internalTransfer}: lá o movimento existiu e
     * só não é receita nem despesa; aqui a linha é um fantasma. Ignorada sai de
     * toda soma, continua no extrato com selo, e volta com um toque — apagar
     * seria irreversível, e reimportar o arquivo não desfaz (o upload é
     * idempotente por hash).
     */
    @Column(nullable = false)
    private boolean ignored;

    /**
     * Uma das duas pernas de um estorno (V29): a compra que saiu e o crédito
     * que voltou.
     *
     * <p>As duas linhas existem no extrato e estão certas — o que estaria
     * errado é somá-las. Quem gastou R$ 4,00 e recebeu R$ 4,00 de volta não
     * gastou nada; sem esta marca o app conta R$ 4,00 de despesa E R$ 4,00 de
     * receita, e os dois totais ficam inflados na mesma medida.
     *
     * <p>Diferente de {@link #internalTransfer}, onde o dinheiro trocou de
     * bolso entre contas do dono; e de {@link #ignored}, onde a linha não
     * deveria existir. Aqui houve movimento, ele foi desfeito, e as duas linhas
     * são legítimas.
     */
    @Column(nullable = false)
    private boolean refunded;

    /**
     * No lado do CRÉDITO, a compra que ele estornou. Nulo no lado da compra.
     *
     * <p>É o que permite a tela dizer "estorno de Click M" em vez de só
     * "estorno", e o que o desfazer usa para soltar as duas pernas juntas.
     */
    @Column(name = "refund_of_id")
    private UUID refundOfId;

    /**
     * No lado da COMPRA, quanto já voltou por estornos PARCIAIS vinculados
     * (V40). Positivo; zero quando nada voltou.
     *
     * <p>É o que faz "abater a compra" valer em toda soma do app sem depender
     * de o crédito cair na mesma janela consultada — o estorno costuma vir na
     * fatura seguinte. Decisão do dono em 17/09/2026 sobre o caso real:
     * R$ 18,50 devolvidos de uma compra de R$ 604,91.
     */
    @Column(name = "refunded_amount", nullable = false)
    @Builder.Default
    private BigDecimal refundedAmount = BigDecimal.ZERO;

    /**
     * O valor que CONTA: a compra menos o que dela já voltou.
     *
     * <p>Para uma compra de −604,91 com 18,50 devolvidos, −586,41. Para uma
     * linha sem estorno parcial, o próprio {@code amount}. Toda soma em Java
     * lê daqui; as consultas JPQL fazem a mesma conta inline.
     *
     * <p>O líquido nunca troca de sinal: se os estornos parciais passarem do
     * valor da compra (−100 com dois créditos de 60), ela vale zero, e não
     * +20 de receita nem R$ 20 de despesa.
     */
    public BigDecimal getNetAmount() {
        if (amount == null) return null;
        if (refundedAmount == null || refundedAmount.signum() == 0) return amount;
        BigDecimal net = amount.add(refundedAmount);
        return net.signum() * amount.signum() < 0 ? BigDecimal.ZERO : net;
    }

    /**
     * Se a linha entra numa soma da visão PESSOAL — a regra da Análise.
     *
     * <p>Ficam fora a perna entre contas do próprio dono, a linha descartada e
     * o par de estorno; é a mesma cláusula de {@code sumByCategory}. O Pix do
     * casal ({@code familyTransfer}) CONTA aqui: para a pessoa ele é receita ou
     * despesa, e só sai na consolidação da casa. Quem soma lê daqui e de
     * {@link #getNetAmount()}, em vez de repetir as três marcas.
     */
    public boolean countsInTotals() {
        return !internalTransfer && !ignored && !refunded;
    }

    /** Quem decidiu ignorar: a varredura de duplicatas, ou a pessoa. */
    @Enumerated(EnumType.STRING)
    @Column(name = "ignored_reason", length = 16)
    private IgnoredReason ignoredReason;

    public enum IgnoredReason {
        /** A varredura pareou esta linha com outra igual de outra fonte. */
        DUPLICATE,
        /** Decisão manual — a varredura nunca a desfaz. */
        USER
    }

    /**
     * Quando a pessoa disse se esta linha é ou não movimentação própria (V47).
     * A resposta é o próprio {@link #internalTransfer}; aqui fica só o fato de
     * que foi ela quem respondeu.
     *
     * <p>Sem este registro, a linha desmarcada à mão ficava igual a uma nunca
     * examinada, e a varredura seguinte a marcava de novo. NULO é "a pessoa
     * nunca opinou": só essas linhas uma varredura, ou o desfazer dela, altera.
     */
    @Column(name = "internal_decided_at")
    private OffsetDateTime internalDecidedAt;

    /** O mesmo registro para {@link #ignored}: descartar ou trazer de volta (V47). */
    @Column(name = "ignored_decided_at")
    private OffsetDateTime ignoredDecidedAt;

    /** O mesmo registro para {@link #familyTransfer} (V47). */
    @Column(name = "family_decided_at")
    private OffsetDateTime familyDecidedAt;

    @Column(nullable = false)
    private OffsetDateTime date;

    @Column(name = "created_at", updatable = false)
    private OffsetDateTime createdAt;

    /**
     * O texto que a UI mostra: o apelido quando existe, senão o descritivo do
     * banco. A precedência mora aqui, num lugar só, porque ela vale para TODA
     * resposta que devolve a descrição — e para nenhum motor: normalização,
     * regras aprendidas, chave de recorrência e dedupe leem {@code description}
     * diretamente e continuam cegos ao apelido.
     */
    public String displayDescription() {
        return displayAlias != null && !displayAlias.isBlank() ? displayAlias : description;
    }

    /**
     * Por onde a linha entrou — EC-195, corrigido na V41.
     *
     * <p>GRAVADO na importação. Era derivado, e a dedução dizia "tem conta de
     * provedor, logo veio da conexão" — o que valia enquanto só o conector
     * carimbava conta. Mas o upload de arquivo também carimba, quando a pessoa
     * diz de qual conta o arquivo é (na hora ou depois), e a partir daí cada
     * linha daquele arquivo se apresentava como se tivesse vindo do conector.
     * Amarrar um fato imutável — como a linha entrou — a um campo que muda
     * depois era a causa raiz, e nenhuma troca na ordem dos testes resolvia.
     *
     * <p>A dedução antiga sobrevive como último recurso, e só alcança quem não
     * tem upload nenhum: o histórico anterior ao registro de origem, para o
     * qual não há o que backfillar e nada muda.
     *
     * <p>Note o que isto NÃO responde: "o conector enxerga esta linha?". Essa é
     * outra pergunta, e quem a responde é a conta ({@code accountId} de uma
     * conta vinculada). Uma linha que entrou por arquivo e depois foi
     * reconhecida pelo conector continua tendo entrado por arquivo.
     */
    public ImportSource importSource() {
        if (importSourceStored != null) return importSourceStored;
        if (accountId != null) return ImportSource.CONNECTION;
        if (uploadId != null) return ImportSource.FILE;
        return ImportSource.UNKNOWN;
    }

    /**
     * <b>UNKNOWN não é falha</b>: é o histórico importado antes de a origem
     * existir, e é a maioria do extrato de quem sempre importou arquivo na mão.
     * Dizer "não sei de onde veio" é a resposta honesta, e é melhor do que
     * atribuir uma procedência que ninguém registrou.
     */
    public enum ImportSource {
        /** Sincronização com a instituição, pelo Open Finance. */
        CONNECTION,
        /** Arquivo que o usuário enviou (CSV, OFX, PDF, XLSX, TXT). */
        FILE,
        /** Anterior ao registro de origem. */
        UNKNOWN
    }

    @PrePersist
    protected void onCreate() {
        this.createdAt = OffsetDateTime.now();
        // histórico pré-feature e caminhos sem motor entram como confirmados
        if (this.reviewStatus == null) this.reviewStatus = ReviewStatus.CONFIRMED;
    }
}