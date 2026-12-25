package br.com.economize.service;

import br.com.economize.dto.analytics.CommitmentsResponse;
import br.com.economize.dto.analytics.CommitmentsResponse.CommitmentMonth;
import br.com.economize.dto.analytics.IncomePatternResponse;
import br.com.economize.dto.recurrence.CreateRecurringSeriesRequest;
import br.com.economize.dto.recurrence.UpdateRecurringSeriesRequest;
import br.com.economize.model.BankTransaction;
import br.com.economize.model.IncomeSource;
import br.com.economize.model.RecurringSeries;
import br.com.economize.model.User;
import br.com.economize.repository.BankTransactionRepository;
import br.com.economize.repository.IncomeSourceRepository;
import br.com.economize.repository.RecurringSeriesRepository;
import br.com.economize.repository.UserRepository;
import br.com.economize.service.recurrence.RecurrenceDetectionService;
import br.com.economize.service.recurrence.RecurringDebtResolver;
import br.com.economize.service.recurrence.RecurringSeriesService;
import br.com.economize.service.wish.IncomePatternService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Parcelas e compromissos contra a renda — a pergunta do Painel de Dívidas.
 *
 * <p><b>Contra banco e com os serviços de verdade.</b> O que o painel faz é
 * juntar a projeção de parcelas com as recorrências, e é na junção que se conta
 * a mesma dívida duas vezes ou nenhuma. Com os dois serviços dublados, o teste
 * descreveria um par que eles nunca produzem juntos. Aqui o extrato é gravado, a
 * varredura de recorrência roda e o painel lê o que ela deixou.
 *
 * <p>Hoje é 13/11/2026; a janela padrão dos testes começa em novembro.
 */
@DataJpaTest
@Import({CommitmentPanelService.class, InstallmentProjectionService.class,
        RecurringSeriesService.class, RecurringDebtResolver.class, RecurrenceDetectionService.class,
        CommitmentPanelServiceTest.RelogioFixo.class})
class CommitmentPanelServiceTest {

    private static final String EMAIL = "dono@economize.test";
    private static final LocalDate HOJE = LocalDate.of(2026, 11, 13);
    private static final BigDecimal QUARENTA = new BigDecimal("40");

    @TestConfiguration
    static class RelogioFixo {
        @Bean
        Clock clock() {
            ZoneId zona = ZoneId.of("America/Sao_Paulo");
            return Clock.fixed(HOJE.atTime(12, 0).atZone(zona).toInstant(), zona);
        }
    }

    @Autowired
    private CommitmentPanelService service;
    @Autowired
    private InstallmentProjectionService projection;
    @Autowired
    private RecurrenceDetectionService detection;
    @Autowired
    private RecurringSeriesService recurringSeriesService;
    @Autowired
    private RecurringDebtResolver recurringDebtResolver;
    @Autowired
    private RecurringSeriesRepository seriesRepository;
    @Autowired
    private BankTransactionRepository transactionRepository;
    @Autowired
    private IncomeSourceRepository incomeSourceRepository;
    @Autowired
    private UserRepository userRepository;
    // Medir a renda no extrato é outro assunto, com suíte própria
    @MockitoBean
    private IncomePatternService incomePatternService;

    private User user;

    @BeforeEach
    void setUp() {
        user = userRepository.save(User.builder().email(EMAIL).name("Dono").password("x")
                .createdAt(OffsetDateTime.now(ZoneOffset.UTC)).build());
    }

    // ------------------------------------------------------------------
    // soma, percentual e limite
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Soma parcelas e dívidas por mês e calcula o percentual da renda")
    void somaPorMes() {
        // 1/3 vista em novembro: faltam dezembro e janeiro
        gasto("Loja X - Parcela 1/3", "2026-11-05", "100.00");
        // Falta só a de novembro
        gasto("Mercadolivre - Parcela 2/3", "2026-10-08", "50.00");
        mensal("Financiamento veiculo", "2026-10-20", "800.00", "800.00", "800.00");
        // Assinatura não é dívida
        mensal("Netflix", "2026-10-25", "40.00", "40.00", "40.00");
        salario("5000.00");

        CommitmentsResponse r = painel(3);

        assertThat(r.income().amount()).isEqualByComparingTo("5000.00");
        assertThat(r.income().origin()).isEqualTo("SOURCES");
        assertThat(r.income().ignoredSources()).isZero();
        assertThat(r.months()).extracting(CommitmentMonth::month)
                .containsExactly("2026-11", "2026-12", "2027-01");
        assertThat(r.months()).extracting(CommitmentMonth::partial).containsExactly(true, false, false);
        assertThat(parcelas(r)).containsExactly("50.00", "100.00", "100.00");
        assertThat(dividas(r)).containsExactly("800.00", "800.00", "800.00");
        assertThat(r.months().get(0).total()).isEqualByComparingTo("850.00");
        assertThat(r.months().get(0).shareOfIncome()).isEqualByComparingTo("17.0");
        assertThat(r.months().get(1).shareOfIncome()).isEqualByComparingTo("18.0");
        assertThat(r.peakSharePct()).isEqualByComparingTo("18.0");
        assertThat(r.aboveThreshold()).isFalse();
        verifyNoInteractions(incomePatternService);
    }

    @Test
    @DisplayName("Acima de 40% da renda o mês avisa; o limite vem na resposta")
    void avisaAcimaDoLimite() {
        gasto("Loja X - Parcela 1/2", "2026-11-05", "100.00");
        mensal("Financiamento veiculo", "2026-11-05", "800.00", "800.00", "800.00");
        salario("2000.00");

        CommitmentsResponse r = painel(3);

        assertThat(r.thresholdPct()).isEqualByComparingTo("40");
        assertThat(r.months().get(1).shareOfIncome()).isEqualByComparingTo("45.0");
        assertThat(r.months().get(1).aboveThreshold()).isTrue();
        assertThat(r.months().get(2).aboveThreshold()).isFalse();
        assertThat(r.aboveThreshold()).isTrue();
        assertThat(r.peakSharePct()).isEqualByComparingTo("45.0");

        // O limite é parâmetro: a 50% o mesmo mês não avisa
        assertThat(service.panel(user, HOJE, 3, new BigDecimal("50")).aboveThreshold()).isFalse();
    }

    @Test
    @DisplayName("Exatamente no limite não avisa: o aviso é para quem PASSA de 40%")
    void exatamenteNoLimite() {
        mensal("Emprestimo pessoal", "2026-11-05", "800.00", "800.00", "800.00");
        salario("2000.00");

        CommitmentsResponse r = painel(2);

        assertThat(r.months().get(1).shareOfIncome()).isEqualByComparingTo("40.0");
        assertThat(r.aboveThreshold()).isFalse();
    }

    @Test
    @DisplayName("40,04% passa de 40%: a comparação é com o valor, não com o arredondado")
    void comparaSemArredondar() {
        mensal("Emprestimo pessoal", "2026-11-05", "4004.00", "4004.00", "4004.00");
        salario("10000.00");

        CommitmentsResponse r = painel(2);

        assertThat(r.months().get(1).shareOfIncome()).isEqualByComparingTo("40.0");
        assertThat(r.months().get(1).aboveThreshold()).isTrue();
        assertThat(r.aboveThreshold()).isTrue();
    }

    // ------------------------------------------------------------------
    // a mesma dívida vista pela projeção e pela recorrência
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Empréstimo parcelado entra uma vez e para na última parcela")
    void paraNaUltimaParcela() {
        numerada("Emprestimo pessoal parcela %d/12", 10, "2026-11-10", "500.00", "500.00", "500.00");
        salario("1200.00");

        CommitmentsResponse r = painel(6);

        assertThat(totais(r)).containsExactly("0.00", "500.00", "500.00", "0.00", "0.00", "0.00");
        assertThat(parcelas(r)).containsExactly("0.00", "500.00", "500.00", "0.00", "0.00", "0.00");
        assertThat(r.months().get(3).aboveThreshold()).isFalse();
    }

    @Test
    @DisplayName("Empréstimo quitado não volta como dívida")
    void emprestimoQuitado() {
        numerada("Emprestimo pessoal parcela %d/12", 12, "2026-11-10", "500.00", "500.00", "500.00");
        salario("1200.00");

        assertThat(painel(6).months()).allSatisfy(m -> assertThat(m.total()).isZero());
    }

    @Test
    @DisplayName("Financiamento longo, que só a recorrência vê, também acaba")
    void financiamentoLongoAcaba() {
        numerada("Financiamento veiculo %d/48", 46, "2026-11-10", "500.00", "500.00", "500.00");

        assertThat(dividas(painel(6))).containsExactly("0.00", "500.00", "500.00", "0.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Financiamento longo quitado não volta como dívida")
    void financiamentoLongoQuitado() {
        numerada("Financiamento veiculo %d/48", 48, "2026-11-10", "500.00", "500.00", "500.00");

        assertThat(painel(6).months()).allSatisfy(m -> assertThat(m.total()).isZero());
    }

    @Test
    @DisplayName("Cobrança que desliza de mês não perde a última parcela")
    void ultimaParcelaDeslizada() {
        // Âncora no comecinho do mês; a de novembro caiu no fim de outubro
        gasto("Financiamento veiculo 44/48", "2026-08-02", "500.00");
        gasto("Financiamento veiculo 45/48", "2026-09-02", "500.00");
        gasto("Financiamento veiculo 46/48", "2026-10-02", "500.00");
        gasto("Financiamento veiculo 47/48", "2026-10-31", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("0.00", "500.00", "0.00");
    }

    @Test
    @DisplayName("Parcela que varia de valor é a mesma dívida, contada uma vez")
    void parcelaDecrescente() {
        numerada("Financiamento %d/24", 15, "2026-11-10",
                "1000.00", "980.00", "960.00", "940.00", "920.00", "900.00");
        salario("2300.00");

        CommitmentsResponse r = painel(3);

        assertThat(parcelas(r)).containsExactly("0.00", "900.00", "900.00");
        assertThat(dividas(r)).containsExactly("0.00", "0.00", "0.00");
        assertThat(r.months().get(1).shareOfIncome()).isEqualByComparingTo("39.1");
        assertThat(r.aboveThreshold()).isFalse();
    }

    @Test
    @DisplayName("Apelido na linha do extrato não separa a dívida da sua projeção")
    void apelidoNaoDuplica() {
        numerada("Financiamento %d/24", 15, "2026-11-10",
                "1000.00", "980.00", "960.00", "940.00", "920.00", "900.00");
        BankTransaction ultima = transactionRepository.findAllByUserIdOrderByDateDesc(user.getId()).get(0);
        ultima.setDisplayAlias("Carro");
        transactionRepository.saveAndFlush(ultima);

        assertThat(totais(painel(2))).containsExactly("0.00", "900.00");
    }

    @Test
    @DisplayName("Duas dívidas de mesmo valor continuam sendo duas")
    void mesmoValorDividasDiferentes() {
        numerada("Emprestimo pessoal parcela %d/12", 8, "2026-11-10", "500.00", "500.00", "500.00");
        mensal("Consorcio imovel", "2026-11-05", "500.00", "500.00", "500.00");

        CommitmentsResponse r = painel(2);

        assertThat(parcelas(r)).containsExactly("0.00", "500.00");
        assertThat(dividas(r)).containsExactly("0.00", "500.00");
    }

    @Test
    @DisplayName("Prestação sem número de parcela é dívida: a projeção não a vê")
    void prestacaoSemNumero() {
        mensal("Prestacao casa", "2026-11-10", "1000.00", "1000.00", "1000.00");
        salario("2000.00");

        CommitmentsResponse r = painel(3);

        assertThat(dividas(r)).containsExactly("0.00", "1000.00", "1000.00");
        assertThat(r.months().get(1).shareOfIncome()).isEqualByComparingTo("50.0");
        assertThat(r.aboveThreshold()).isTrue();
    }

    @Test
    @DisplayName("Renomear a série não tira a dívida do painel")
    void renomearMantemDivida() {
        mensal("Financiamento veiculo", "2026-11-10", "800.00", "800.00", "800.00");
        RecurringSeries serie = seriesRepository.findAllByUserId(user.getId()).get(0);
        recurringSeriesService.update(EMAIL, serie.getId(), new UpdateRecurringSeriesRequest(
                "Carro", null, null, null, null, null, null, null, null));

        assertThat(dividas(painel(2))).containsExactly("0.00", "800.00");
    }

    @Test
    @DisplayName("Agendamento à mão, ainda sem lançamento, conta pelo nome")
    void agendamentoSemLancamento() {
        agendar("Financiamento veiculo", "800.00");

        assertThat(dividas(painel(2))).containsExactly("800.00", "800.00");
    }

    @Test
    @DisplayName("Agendamento à mão da dívida que a projeção já conta não soma de novo")
    void agendamentoJaProjetado() {
        gasto("Emprestimo pessoal parcela 2/12", "2026-11-10", "500.00");
        agendar("Emprestimo pessoal", "500.00");

        assertThat(totais(painel(2))).containsExactly("0.00", "500.00");
    }

    @Test
    @DisplayName("Agendamento de valor bem diferente é outra dívida, mesmo com a chave igual")
    void agendamentoDeOutraDivida() {
        gasto("Emprestimo pessoal parcela 2/12", "2026-11-10", "500.00");
        agendar("Emprestimo pessoal", "900.00");

        assertThat(totais(painel(2))).containsExactly("900.00", "1400.00");
    }

    @Test
    @DisplayName("Cobranças estornadas não são dívida a vencer")
    void estornadasNaoContam() {
        mensal("Financiamento veiculo", "2026-11-10", "800.00", "800.00", "800.00");
        transactionRepository.findAllByUserIdOrderByDateDesc(user.getId())
                .forEach(tx -> tx.setRefunded(true));

        assertThat(dividas(painel(2))).containsExactly("0.00", "0.00");
    }

    @Test
    @DisplayName("Parcela que deveria ter caído num mês passado não vira compromisso futuro")
    void mesPassadoFica() {
        // Vista em julho, faltam 3: agosto, setembro e outubro — todos passados
        gasto("Loja Y - Parcela 2/5", "2026-07-10", "70.00");

        assertThat(totais(painel(2))).containsExactly("0.00", "0.00");
    }

    // ------------------------------------------------------------------
    // série que mistura linhas de dívida com outras
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Compra à vista na loja do parcelamento não soma a parcela de novo")
    void compraAVistaNaoDuplicaParcela() {
        mensalNumerada("Loja Xpto - Parcela %d/10", 5, "2026-11-10", "300.00", "300.00", "300.00", "300.00");
        gasto("Loja Xpto", "2026-11-11", "290.00");
        detection.detectByUserId(user.getId());
        salario("1000.00");

        CommitmentsResponse r = painel(3);

        assertThat(totais(r)).containsExactly("0.00", "300.00", "300.00");
        assertThat(r.months().get(1).shareOfIncome()).isEqualByComparingTo("30.0");
        assertThat(r.aboveThreshold()).isFalse();
    }

    @Test
    @DisplayName("Cobrança do empréstimo que veio sem número continua sendo a mesma dívida")
    void emprestimoComLinhaSemNumero() {
        mensalNumerada("Emprestimo pessoal parcela %d/12", 6, "2026-10-10", "500.00", "500.00", "500.00");
        gasto("Emprestimo pessoal", "2026-11-10", "500.00");
        detection.detectByUserId(user.getId());

        CommitmentsResponse r = painel(3);

        // Novembro: a projeção só enxerga parcela numerada, e a 7/12 veio sem número
        assertThat(parcelas(r)).containsExactly("500.00", "500.00", "500.00");
        assertThat(dividas(r)).containsExactly("0.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Parcelamento quitado não volta por causa de compras à vista na mesma loja")
    void quitadoComComprasDepois() {
        mensalNumerada("Loja Xpto - Parcela %d/4", 4, "2026-09-10", "300.00", "300.00", "300.00", "300.00");
        gasto("Loja Xpto", "2026-10-10", "300.00");
        gasto("Loja Xpto", "2026-11-10", "300.00");
        detection.detectByUserId(user.getId());
        salario("700.00");

        CommitmentsResponse r = painel(6);

        assertThat(r.months()).allSatisfy(m -> assertThat(m.total()).isZero());
        assertThat(r.aboveThreshold()).isFalse();
    }

    @Test
    @DisplayName("Nome da série que é só uma parcela antiga não prova dívida hoje")
    void nomeDeParcelaAntiga() {
        mensalNumerada("Loja Xpto - Parcela %d/4", 3, "2026-08-10", "300.00", "300.00", "300.00");
        transactionRepository.findAllByUserIdOrderByDateDesc(user.getId())
                .forEach(tx -> tx.setRefunded(true));
        mensal("Loja Xpto", "2026-11-10", "300.00", "300.00", "300.00");

        assertThat(dividas(painel(2))).containsExactly("0.00", "0.00");
    }

    @Test
    @DisplayName("Um pagamento mínimo conta pelo valor dele, não pela fatura inteira")
    void pagamentoMinimoNaoViraFatura() {
        mensal("Pagamento Fatura cartao", "2026-10-10", "2200.00", "2200.00", "2200.00");
        gasto("Pagamento minimo de fatura", "2026-11-10", "330.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("0.00", "330.00", "330.00");
    }

    @Test
    @DisplayName("Pagamento mínimo seguido de faturas cheias ficou para trás")
    void pagamentoMinimoAntigo() {
        mensal("Pagamento Fatura cartao", "2026-08-10", "2200.00", "2200.00", "2200.00");
        gasto("Pagamento minimo de fatura", "2026-09-10", "330.00");
        gasto("Pagamento Fatura cartao", "2026-10-10", "2200.00");
        gasto("Pagamento Fatura cartao", "2026-11-10", "2200.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("0.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Última parcela paga adiantada não quita as do meio")
    void adiantadaDoFim() {
        mensalNumerada("Financiamento veiculo %d/48", 23, "2026-11-10", "500.00", "500.00", "500.00", "500.00");
        gasto("Financiamento veiculo 48/48", "2026-11-11", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("O mesmo num parcelamento curto, que a projeção dá por encerrado")
    void adiantadaDoFimParcelamentoCurto() {
        mensalNumerada("Emprestimo pessoal parcela %d/12", 6, "2026-11-10", "500.00", "500.00", "500.00");
        gasto("Emprestimo pessoal parcela 12/12", "2026-11-11", "500.00");
        detection.detectByUserId(user.getId());

        // Faltam 7 a 11: de dezembro a abril
        assertThat(totais(painel(7)))
                .containsExactly("0.00", "500.00", "500.00", "500.00", "500.00", "500.00", "0.00");
    }

    @Test
    @DisplayName("Adiantar a última encurta a dívida em uma parcela")
    void adiantadaEncurta() {
        mensalNumerada("Financiamento veiculo %d/48", 45, "2026-11-10", "500.00", "500.00", "500.00");
        gasto("Financiamento veiculo 48/48", "2026-11-11", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(5))).containsExactly("0.00", "500.00", "500.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Duas parcelas no mesmo dia: a ordem de chegada não muda o que falta")
    void mesmoDiaMaiorPrimeiro() {
        mensalNumerada("Financiamento veiculo %d/48", 45, "2026-10-10", "500.00", "500.00", "500.00");
        gasto("Financiamento veiculo 47/48", "2026-11-10", "500.00");
        gasto("Financiamento veiculo 46/48", "2026-11-10", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("O mesmo, com a menor chegando primeiro")
    void mesmoDiaMenorPrimeiro() {
        mensalNumerada("Financiamento veiculo %d/48", 45, "2026-10-10", "500.00", "500.00", "500.00");
        gasto("Financiamento veiculo 46/48", "2026-11-10", "500.00");
        gasto("Financiamento veiculo 47/48", "2026-11-10", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Parcela que faltou no extrato num mês passado não estica a dívida")
    void buracoNoExtrato() {
        gasto("Financiamento veiculo 43/48", "2026-07-10", "500.00");
        gasto("Financiamento veiculo 44/48", "2026-08-10", "500.00");
        gasto("Financiamento veiculo 45/48", "2026-09-10", "500.00");
        gasto("Financiamento veiculo 47/48", "2026-11-10", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Parcela que faltou no extrato não prende o valor na cobrança antiga")
    void buracoComParcelaDecrescente() {
        gasto("Financiamento veiculo 10/48", "2026-06-10", "1000.00");
        mensalNumerada("Financiamento veiculo %d/48", 15, "2026-11-10", "960.00", "940.00", "920.00", "900.00");

        assertThat(dividas(painel(4))).containsExactly("0.00", "900.00", "900.00", "900.00");
    }

    @Test
    @DisplayName("O mesmo quando a que faltou veio sem número")
    void buracoComCobrancaSemNumero() {
        gasto("Financiamento veiculo 10/48", "2026-06-10", "1000.00");
        gasto("Financiamento veiculo", "2026-07-10", "980.00");
        mensalNumerada("Financiamento veiculo %d/48", 15, "2026-11-10", "960.00", "940.00", "920.00", "900.00");

        assertThat(dividas(painel(4))).containsExactly("0.00", "900.00", "900.00", "900.00");
    }

    @Test
    @DisplayName("Plano que pulou um mês conta os meses pela última parcela paga")
    void buracoComMesPulado() {
        gasto("Financiamento veiculo 10/48", "2026-05-10", "500.00");
        mensalNumerada("Financiamento veiculo %d/48", 15, "2026-11-10", "500.00", "500.00", "500.00", "500.00");

        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Depois do buraco, a que caiu dias antes da virada do mês não foi adiantada")
    void buracoComParcelaDeslizada() {
        gasto("Financiamento veiculo 43/48", "2026-08-02", "1000.00");
        gasto("Financiamento veiculo 44/48", "2026-09-02", "980.00");
        gasto("Financiamento veiculo 46/48", "2026-10-31", "900.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(4))).containsExactly("0.00", "900.00", "900.00", "0.00");
    }

    @Test
    @DisplayName("Buraco e parcelas adiantadas no mesmo plano: só as adiantadas ficam de fora")
    void buracoComParcelasAdiantadas() {
        gasto("Financiamento veiculo 10/48", "2026-06-10", "1000.00");
        gasto("Financiamento veiculo 17/48", "2026-06-11", "700.00");
        gasto("Financiamento veiculo 48/48", "2026-06-11", "600.00");
        mensalNumerada("Financiamento veiculo %d/48", 15, "2026-11-10", "960.00", "940.00", "920.00", "900.00");

        // A de janeiro é a 17, já paga
        assertThat(dividas(painel(4))).containsExactly("0.00", "900.00", "0.00", "900.00");
    }

    @Test
    @DisplayName("Compra solta entre duas parcelas não empurra o vencimento da última")
    void compraNaoEmpurraVencimento() {
        mensalNumerada("Loja Xpto - Parcela %d/48", 47, "2026-10-20", "500.00", "500.00", "500.00", "500.00");
        gasto("Loja Xpto", "2026-11-11", "90.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("500.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Dívida renegociada: o contrato antigo, que parou, não soma com o novo")
    void renegociada() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-08-10", "500.00", "500.00", "500.00");
        mensalNumerada("Financiamento veiculo %d/60", 3, "2026-11-10", "350.00", "350.00", "350.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "350.00", "350.00");
    }

    @Test
    @DisplayName("Empréstimo novo, sem número, depois de um quitado é outra dívida")
    void emprestimoNovoDepoisDoQuitado() {
        mensalNumerada("Emprestimo pessoal parcela %d/12", 12, "2026-08-10", "500.00", "500.00", "500.00");
        mensal("Emprestimo pessoal", "2026-11-10", "200.00", "200.00", "200.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "200.00", "200.00");
    }

    @Test
    @DisplayName("Prestação de serviços não é dívida, nem lançada nem agendada")
    void prestacaoDeServicos() {
        mensal("Prestacao de servicos contabeis", "2026-11-10", "400.00", "400.00", "400.00");
        agendar("Prestacao de servicos", "150.00");

        assertThat(dividas(painel(2))).containsExactly("0.00", "0.00");
    }

    // ------------------------------------------------------------------
    // cada dívida com o seu ritmo
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Dois contratos em dias próximos: cada um cobra uma vez por mês")
    void doisContratosEmDiasProximos() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-11-05", "500.00", "500.00", "500.00");
        mensalNumerada("Financiamento veiculo %d/60", 9, "2026-11-10", "350.00", "350.00", "350.00");

        assertThat(cadencia()).isEqualTo(RecurringSeries.Cadence.WEEKLY);
        assertThat(dividas(painel(4))).containsExactly("0.00", "850.00", "850.00", "850.00");
    }

    @Test
    @DisplayName("Os mesmos contratos com oito meses de histórico não somem do painel")
    void doisContratosComHistoricoLongo() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-11-05", vezes(8, "500.00"));
        mensalNumerada("Financiamento veiculo %d/60", 9, "2026-11-10", vezes(8, "350.00"));

        assertThat(cadencia()).isEqualTo(RecurringSeries.Cadence.IRREGULAR);
        assertThat(dividas(painel(4))).containsExactly("0.00", "850.00", "850.00", "850.00");
    }

    @Test
    @DisplayName("Contratos em quinzenas diferentes: cada vencimento no seu dia")
    void doisContratosEmQuinzenas() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-11-05", vezes(6, "500.00"));
        mensalNumerada("Financiamento veiculo %d/60", 9, "2026-10-20", vezes(6, "350.00"));

        assertThat(cadencia()).isEqualTo(RecurringSeries.Cadence.IRREGULAR);
        assertThat(dividas(painel(4))).containsExactly("350.00", "850.00", "850.00", "850.00");
    }

    @Test
    @DisplayName("Compras toda semana na loja não tornam a parcela semanal")
    void comprasSemanaisNaLojaDaParcela() {
        mensalNumerada("Loja Xpto - Parcela %d/48", 12, "2026-11-10", "500.00", "500.00", "500.00");
        semanal("Loja Xpto", "2026-11-12", 9, "50.00");

        assertThat(cadencia()).isEqualTo(RecurringSeries.Cadence.WEEKLY);
        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Contratos no mesmo dia: a série já era mensal")
    void doisContratosNoMesmoDia() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-11-10", "500.00", "500.00", "500.00");
        mensalNumerada("Financiamento veiculo %d/60", 9, "2026-11-10", "350.00", "350.00", "350.00");

        assertThat(cadencia()).isEqualTo(RecurringSeries.Cadence.MONTHLY);
        assertThat(dividas(painel(4))).containsExactly("0.00", "850.00", "850.00", "850.00");
    }

    @Test
    @DisplayName("Contratos de mesmo prazo e textos diferentes na mesma série são duas dívidas")
    void doisContratosDeMesmoPrazo() {
        for (int antes = 0; antes < 3; antes++) {
            gasto("Credito imobiliario Apartamento " + (12 - antes) + "/60", mesesAntes("2026-11-05", antes), "500.00");
        }
        // A varredura só roda com os dois no extrato, e a palavra em comum os junta
        mensalNumerada("Credito imobiliario %d/60", 30, "2026-11-10", vezes(6, "350.00"));

        assertThat(seriesRepository.findAllByUserId(user.getId())).hasSize(1);
        assertThat(dividas(painel(4))).containsExactly("0.00", "850.00", "850.00", "850.00");
    }

    @Test
    @DisplayName("Compras toda semana na loja não tornam semanal a dívida sem número")
    void comprasSemanaisNaLojaDaDividaSemNumero() {
        mensal("Loja Supermoveis prestacao", "2026-11-10", "500.00", "500.00", "500.00");
        semanal("Loja Supermoveis", "2026-11-12", 9, "50.00");

        assertThat(cadencia()).isEqualTo(RecurringSeries.Cadence.WEEKLY);
        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Compras semanais estornadas também não mudam o ritmo da parcela")
    void comprasSemanaisEstornadas() {
        mensalNumerada("Loja Xpto - Parcela %d/48", 12, "2026-11-10", "500.00", "500.00", "500.00");
        semanal("Loja Xpto", "2026-11-12", 9, "50.00");
        transactionRepository.findAllByUserIdOrderByDateDesc(user.getId()).stream()
                .filter(tx -> tx.getDescription().equals("Loja Xpto"))
                .forEach(tx -> tx.setRefunded(true));

        assertThat(dividas(painel(4))).containsExactly("0.00", "500.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Uma só cobrança da dívida entre compras semanais vence no mês seguinte")
    void umaCobrancaEntreComprasSemanais() {
        semanal("Loja Xpto", "2026-11-12", 9, "50.00");
        gasto("Loja Xpto parcela", "2026-11-10", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("0.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Série agendada à mão mantém o ritmo e o dia escolhidos")
    void agendadaMantemORitmo() {
        agendar("Financiamento veiculo", "500.00");
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-11-05", "500.00", "500.00", "500.00");
        mensalNumerada("Financiamento veiculo %d/60", 9, "2026-11-10", "450.00", "450.00", "450.00");

        assertThat(cadencia()).isEqualTo(RecurringSeries.Cadence.MONTHLY);
        // O agendamento diz dia 20: é o vencimento mais perto de um mês depois
        assertThat(recurringDebtResolver.debtsOf(user.getId(),
                transactionRepository.findCountedExpenses(user.getId()), HOJE, LocalDate.of(2026, 12, 31)))
                .allSatisfy(d -> assertThat(d.dueDates()).allMatch(dia -> dia.getDayOfMonth() == 20));
    }

    @Test
    @DisplayName("O resolvedor não confia no extrato que recebe: ignorada, estornada e entrada não são dívida")
    void resolvedorFiltraOExtratoRecebido() {
        gasto("Loja Alfa - Parcela 1/3", "2026-11-05", "100.00");
        gasto("Loja Bravo - Parcela 1/3", "2026-11-05", "200.00");
        gasto("Loja Charlie - Parcela 1/3", "2026-11-05", "300.00");
        gasto("Loja Delta - Parcela 1/3", "2026-11-05", "400.00");
        List<BankTransaction> extrato = transactionRepository.findAllByUserIdOrderByDateDesc(user.getId());
        for (BankTransaction tx : extrato) {
            if (tx.getDescription().contains("Bravo")) tx.setIgnored(true);
            if (tx.getDescription().contains("Charlie")) tx.setRefunded(true);
            if (tx.getDescription().contains("Delta")) tx.setAmount(tx.getAmount().abs());
        }

        assertThat(recurringDebtResolver.debtsOf(user.getId(), extrato, HOJE, LocalDate.of(2027, 1, 31)))
                .singleElement()
                .satisfies(divida -> assertThat(divida.amount()).isEqualByComparingTo("100.00"));
    }

    // ------------------------------------------------------------------
    // duas dívidas sem número na mesma série
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Dois empréstimos sem número, de valores estáveis e diferentes, somam")
    void doisEmprestimosSemNumero() {
        mensal("Emprestimo pessoal", "2026-11-10", vezes(4, "500.00"));
        mensal("Emprestimo pessoal", "2026-11-10", vezes(4, "300.00"));

        assertThat(dividas(painel(3))).containsExactly("0.00", "800.00", "800.00");
    }

    @Test
    @DisplayName("O mesmo em dias diferentes: cada empréstimo vence no seu dia")
    void doisEmprestimosEmDiasDiferentes() {
        mensal("Emprestimo pessoal", "2026-11-05", vezes(4, "500.00"));
        mensal("Emprestimo pessoal", "2026-10-20", vezes(4, "300.00"));

        assertThat(dividas(painel(3))).containsExactly("300.00", "800.00", "800.00");
    }

    @Test
    @DisplayName("Empréstimos de mesmo valor se separam pelo texto do extrato")
    void doisEmprestimosPeloTexto() {
        mensal("Emprestimo pessoal contrato 1001", "2026-11-10", vezes(4, "300.00"));
        mensal("Emprestimo pessoal contrato 2002", "2026-11-10", vezes(4, "300.00"));
        assertThat(seriesRepository.findAllByUserId(user.getId())).hasSize(1);

        assertThat(dividas(painel(3))).containsExactly("0.00", "600.00", "600.00");
    }

    @Test
    @DisplayName("Dos dois empréstimos, o que parou de cobrar sai da conta")
    void umDosEmprestimosParou() {
        mensal("Emprestimo pessoal", "2026-11-10", vezes(6, "500.00"));
        mensal("Emprestimo pessoal", "2026-08-10", vezes(4, "300.00"));

        assertThat(dividas(painel(3))).containsExactly("0.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Uma cobrança extra num mês só não prova uma segunda dívida")
    void cobrancaExtraNaoESegundaDivida() {
        mensal("Emprestimo pessoal", "2026-11-10", vezes(4, "500.00"));
        gasto("Emprestimo pessoal", "2026-11-10", "300.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("0.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Empréstimo reajustado é uma dívida só: os valores não convivem no mesmo mês")
    void reajusteNaoESegundaDivida() {
        mensal("Emprestimo pessoal", "2026-11-10",
                "500.00", "500.00", "500.00", "600.00", "600.00", "600.00");

        assertThat(dividas(painel(2))).containsExactly("0.00", "600.00");
    }

    @Test
    @DisplayName("Valor editado à mão vale para a série inteira")
    void valorEditadoNaoSeSepara() {
        mensal("Emprestimo pessoal", "2026-11-10", vezes(4, "500.00"));
        mensal("Emprestimo pessoal", "2026-11-10", vezes(4, "300.00"));
        RecurringSeries serie = seriesRepository.findAllByUserId(user.getId()).get(0);
        recurringSeriesService.update(EMAIL, serie.getId(), new UpdateRecurringSeriesRequest(
                null, null, null, null, new BigDecimal("750.00"), null, null, null, null));

        assertThat(dividas(painel(2))).containsExactly("0.00", "750.00");
    }

    // ------------------------------------------------------------------
    // todo plano numerado, com o valor de quem o informou
    // ------------------------------------------------------------------

    private enum Ultima { NO_DIA, TARDE_NO_MES, NO_MES_ANTERIOR }

    /**
     * Numerado ou não × tamanho do plano × cobranças vistas × só dívida ou com
     * compra na mesma loja × valor da pessoa ou detectado × quando a última caiu.
     * Tamanho zero é a dívida sem número.
     */
    static Stream<Arguments> tabela() {
        List<Arguments> casos = new ArrayList<>();
        for (int total : new int[]{0, 2, 36, 37, 96}) {
            for (int vistas = 1; vistas <= 3; vistas++) {
                if (total == 2 && vistas == 3) continue;
                for (boolean mista : new boolean[]{false, true}) {
                    for (boolean valorDado : new boolean[]{false, true}) {
                        for (Ultima ultima : Ultima.values()) {
                            casos.add(Arguments.of(total, vistas, mista, valorDado, ultima));
                        }
                    }
                }
            }
        }
        return casos.stream();
    }

    @ParameterizedTest(name = "total {0}, vistas {1}, mista {2}, valor dado {3}, última {4}")
    @MethodSource("tabela")
    @DisplayName("Painel, projeção e extrato respondem o mesmo em cada caso")
    void tabelaDeDividas(int total, int vistas, boolean mista, boolean valorDado, Ultima ultima) {
        LocalDate hoje = LocalDate.of(2026, 11, 30);
        int dia = ultima == Ultima.NO_MES_ANTERIOR ? 2 : 10;
        LocalDate paga = LocalDate.of(2026, 11, switch (ultima) {
            case NO_DIA -> 10;
            case TARDE_NO_MES -> 28;
            case NO_MES_ANTERIOR -> 30;
        });
        // A que deslizou é a de dezembro: a de novembro caiu no dia 2
        YearMonth mesDaUltima = YearMonth.of(2026, ultima == Ultima.NO_MES_ANTERIOR ? 12 : 11);
        for (int n = 1; n <= vistas; n++) {
            LocalDate quando = n == vistas ? paga : mesDaUltima.minusMonths(vistas - n).atDay(dia);
            gasto("Credimoveis - Prestacao" + (total > 0 ? " " + n + "/" + total : ""),
                    quando.toString(), "1000.00");
        }
        if (mista) gasto("Credimoveis", "2026-10-20", "50.00");
        detection.detectByUserId(user.getId());
        if (valorDado) {
            List<RecurringSeries> series = seriesRepository.findAllByUserId(user.getId());
            if (series.isEmpty()) {
                recurringSeriesService.create(EMAIL, new CreateRecurringSeriesRequest("Credimoveis - Prestacao",
                        "EXPENSE", "MONTHLY", dia, new BigDecimal("1100.00"), null, null, "Credimoveis", null, null));
            } else {
                editarValor("1100.00");
            }
        }

        CommitmentsResponse r = service.panel(user, hoje, 12, QUARENTA);

        List<String> esperado = new ArrayList<>(Collections.nCopies(12, "0.00"));
        String valor = valorDado ? "1100.00" : "1000.00";
        if (total > 0) {
            // Uma cobrança só não mostra o dia de costume: vale o mês em que caiu
            YearMonth vista = vistas == 1 ? YearMonth.from(paga) : mesDaUltima;
            for (int n = 1; n <= total - vistas; n++) {
                int i = (int) ChronoUnit.MONTHS.between(YearMonth.of(2026, 11), vista.plusMonths(n));
                if (i < 12) esperado.set(i, valor);
            }
            assertThat(totais(r)).isEqualTo(esperado);
            boolean curto = total <= InstallmentProjectionService.MAX_PARCELAS;
            assertThat(curto ? dividas(r) : parcelas(r)).containsOnly("0.00");
            List<InstallmentProjectionService.Series> projetadas =
                    projection.overviewFor(EMAIL, YearMonth.from(hoje)).series();
            assertThat(projetadas).hasSize(curto ? 1 : 0);
            projetadas.forEach(p -> {
                assertThat(p.remaining()).isEqualTo(total - vistas);
                assertThat(p.lastMonth()).isEqualTo(vista.plusMonths(total - vistas).toString());
            });
        } else {
            // Sem número só a recorrência prova a dívida, e a data é a da série
            List<RecurringSeries> series = seriesRepository.findAllByUserId(user.getId());
            assertThat(series).hasSize(vistas == 3 || valorDado || (mista && vistas == 2) ? 1 : 0);
            assertThat(totais(r)).allMatch(v -> v.equals("0.00") || v.equals(valor));
            if (!series.isEmpty()) assertThat(totais(r).subList(2, 12)).containsOnly(valor);
        }
    }

    @Test
    @DisplayName("Financiamento novo conta desde a primeira parcela numerada")
    void financiamentoNovo() {
        mensalNumerada("Financiamento veiculo %d/48", 2, "2026-11-10", "500.00", "500.00");
        salario("1000.00");

        CommitmentsResponse r = painel(3);

        assertThat(seriesRepository.findAllByUserId(user.getId())).isEmpty();
        assertThat(dividas(r)).containsExactly("0.00", "500.00", "500.00");
        assertThat(r.aboveThreshold()).isTrue();
    }

    @Test
    @DisplayName("Plano novo que parou de cobrar fica para trás, como a série parada")
    void financiamentoNovoQueParou() {
        mensalNumerada("Financiamento veiculo %d/48", 2, "2026-05-10", "500.00", "500.00");
        gasto("Padaria", "2026-11-10", "20.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Parcela que a varredura ainda não vinculou segue o plano da série")
    void parcelaAindaSemVinculo() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-10-10", "500.00", "500.00", "500.00");
        gasto("Financiamento veiculo 13/48", "2026-11-10", "500.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Série descartada não volta pelas parcelas dela")
    void serieDescartada() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-11-10", "500.00", "500.00", "500.00");
        recurringSeriesService.delete(EMAIL, seriesRepository.findAllByUserId(user.getId()).get(0).getId());

        assertThat(dividas(painel(3))).containsExactly("0.00", "0.00", "0.00");
    }

    @Test
    @DisplayName("Agendamento à mão do financiamento longo não soma com a parcela dele")
    void agendamentoDeFinanciamentoLongo() {
        gasto("Financiamento veiculo 2/48", "2026-11-10", "500.00");
        agendar("Financiamento veiculo", "500.00");

        assertThat(totais(painel(3))).containsExactly("0.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Valor editado vale também quando há uma compra na mesma série")
    void valorEditadoComCompra() {
        gasto("Credimoveis", "2026-10-20", "50.00");
        mensal("Credimoveis - Prestacao", "2026-11-10", vezes(4, "1000.00"));
        editarValor("1100.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "1100.00", "1100.00");
    }

    @Test
    @DisplayName("Com vários planos na série editada, cada um mantém o valor que cobra")
    void valorEditadoComVariosPlanos() {
        mensalNumerada("Financiamento veiculo %d/48", 12, "2026-11-05", "500.00", "500.00", "500.00");
        mensalNumerada("Financiamento veiculo %d/60", 9, "2026-11-10", "350.00", "350.00", "350.00");
        editarValor("900.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "850.00", "850.00");
    }

    @Test
    @DisplayName("Duas compras iguais na mesma loja: o valor editado não conta duas vezes")
    void valorEditadoComComprasIguais() {
        mensalNumerada("Loja Xpto - Parcela %d/10", 4, "2026-11-05", "300.00", "300.00", "300.00");
        mensalNumerada("Loja Xpto - Parcela %d/10", 4, "2026-11-10", "200.00", "200.00", "200.00");
        editarValor("600.00");

        assertThat(totais(painel(3))).containsExactly("0.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Valor editado vai para o plano que segue aberto, não para o quitado")
    void valorEditadoComPlanoQuitado() {
        mensalNumerada("Financiamento veiculo %d/40", 40, "2026-08-10", "500.00", "500.00", "500.00");
        mensalNumerada("Financiamento veiculo %d/60", 3, "2026-11-10", "350.00", "350.00", "350.00");
        editarValor("370.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "370.00", "370.00");
    }

    @Test
    @DisplayName("Editar só o dia não faz do valor das compras o valor da dívida")
    void editarODiaNaoDaValor() {
        mensalNumerada("Loja Xpto - Parcela %d/48", 12, "2026-11-10", "500.00", "500.00", "500.00");
        semanal("Loja Xpto", "2026-11-12", 9, "50.00");
        RecurringSeries serie = seriesRepository.findAllByUserId(user.getId()).get(0);
        assertThat(serie.getExpectedAmount()).isEqualByComparingTo("50.00");
        recurringSeriesService.update(EMAIL, serie.getId(), new UpdateRecurringSeriesRequest(
                null, null, null, null, null, "MONTHLY", 10, null, null));

        assertThat(dividas(painel(3))).containsExactly("0.00", "500.00", "500.00");
    }

    @Test
    @DisplayName("Parcela longa que varia segue a última cobrança, como na projeção")
    void parcelaLongaDecrescente() {
        numerada("Financiamento %d/48", 15, "2026-11-10",
                "1000.00", "980.00", "960.00", "940.00", "920.00", "900.00");

        assertThat(dividas(painel(3))).containsExactly("0.00", "900.00", "900.00");
    }

    @Test
    @DisplayName("Parcela paga no fim do mês não empurra a seguinte")
    void parcelaAtrasadaNoMes() {
        mensalNumerada("Financiamento veiculo %d/48", 45, "2026-10-10", vezes(5, "500.00"));
        gasto("Financiamento veiculo 46/48", "2026-11-28", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(service.panel(user, LocalDate.of(2026, 11, 30), 4, QUARENTA)))
                .containsExactly("0.00", "500.00", "500.00", "0.00");
    }

    @Test
    @DisplayName("Parcela que deslizou para o mês seguinte não adia as outras")
    void parcelaDeslizadaParaFrente() {
        gasto("Financiamento veiculo 44/48", "2026-08-30", "500.00");
        gasto("Financiamento veiculo 45/48", "2026-09-30", "500.00");
        gasto("Financiamento veiculo 46/48", "2026-11-01", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("500.00", "500.00", "0.00");
    }

    @Test
    @DisplayName("Parcela do mês que ainda não apareceu é devida, com 36 ou com 37")
    void parcelaDoMesEmAtraso() {
        mensalNumerada("Financiamento veiculo %d/36", 10, "2026-10-05", "500.00", "500.00", "500.00");
        mensalNumerada("Consorcio imovel %d/37", 10, "2026-10-05", "300.00", "300.00", "300.00");

        CommitmentsResponse r = painel(2);

        assertThat(parcelas(r)).containsExactly("500.00", "500.00");
        assertThat(dividas(r)).containsExactly("300.00", "300.00");
    }

    @Test
    @DisplayName("A parcela do mês que veio sem número já está paga")
    void parcelaDoMesSemNumero() {
        mensalNumerada("Financiamento veiculo %d/48", 46, "2026-10-10", "500.00", "500.00", "500.00");
        gasto("Financiamento veiculo", "2026-11-10", "500.00");
        detection.detectByUserId(user.getId());

        assertThat(dividas(painel(3))).containsExactly("0.00", "500.00", "0.00");
    }

    private void editarValor(String valor) {
        RecurringSeries serie = seriesRepository.findAllByUserId(user.getId()).get(0);
        recurringSeriesService.update(EMAIL, serie.getId(), new UpdateRecurringSeriesRequest(
                null, null, null, null, new BigDecimal(valor), null, null, null, null));
    }

    // ------------------------------------------------------------------
    // renda
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Sem renda confirmada não há percentual nem aviso — e vale não conta como renda")
    void semRenda() {
        mensal("Financiamento veiculo", "2026-11-05", "800.00", "800.00", "800.00");
        fonte(IncomeSource.Kind.MEAL_VOUCHER, "900.00", true);
        fonte(IncomeSource.Kind.SALARY, "5000.00", false);

        CommitmentsResponse r = painel(3);

        assertThat(r.income()).isEqualTo(new CommitmentsResponse.CommitmentIncome(null, "NONE", 0, 0));
        assertThat(r.months()).allSatisfy(m -> {
            assertThat(m.shareOfIncome()).isNull();
            assertThat(m.aboveThreshold()).isFalse();
        });
        assertThat(r.months().get(1).total()).isEqualByComparingTo("800.00");
        assertThat(r.peakSharePct()).isNull();
        assertThat(r.aboveThreshold()).isFalse();
        verifyNoInteractions(incomePatternService);
    }

    @Test
    @DisplayName("Renda que arredonda para zero é renda desconhecida, não erro")
    void rendaQueArredondaParaZero() {
        fonte(IncomeSource.Kind.SALARY, "0.001", true);

        CommitmentsResponse r = painel(1);

        assertThat(r.income()).isEqualTo(new CommitmentsResponse.CommitmentIncome(null, "NONE", 0, 1));
        assertThat(r.months().get(0).shareOfIncome()).isNull();
    }

    @Test
    @DisplayName("Fonte cadastrada sem valor usa o padrão medido no extrato")
    void rendaMedida() {
        IncomeSource semValor = fonte(IncomeSource.Kind.SALARY, null, true);
        IncomePatternResponse.Pattern padrao = new IncomePatternResponse.Pattern(
                "BUSINESS_DAY_FROM_START", 5, 4, 6, 4, HOJE.minusMonths(4), HOJE.minusMonths(1),
                new BigDecimal("3000.00"), "HIGH", "por volta do 5º dia útil");
        medido(new IncomePatternResponse.SourcePattern(semValor.getId(), null, "SALARY", "Salário",
                true, "MEASURED", padrao, List.of(), List.of(), null));

        CommitmentsResponse r = painel(1);

        assertThat(r.income().amount()).isEqualByComparingTo("3000.00");
        assertThat(r.income().origin()).isEqualTo("MEASURED");
        assertThat(r.income().sources()).isEqualTo(1);
        assertThat(r.income().ignoredSources()).isZero();
    }

    @Test
    @DisplayName("Fonte confirmada sem valor nem histórico é contada como ignorada")
    void rendaParcial() {
        salario("3000.00");
        fonte(IncomeSource.Kind.OTHER, null, true);
        medido();

        CommitmentsResponse r = painel(1);

        assertThat(r.income().amount()).isEqualByComparingTo("3000.00");
        assertThat(r.income().origin()).isEqualTo("SOURCES");
        assertThat(r.income().sources()).isEqualTo(1);
        assertThat(r.income().ignoredSources()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // parâmetros
    // ------------------------------------------------------------------

    @Test
    @DisplayName("Janela e limite fora da faixa respondem erro de validação")
    void validaParametros() {
        assertThatThrownBy(() -> service.panel(EMAIL, 13, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.panel(EMAIL, 0, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.panel(EMAIL, 6, new BigDecimal("101")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.panel(EMAIL, 6, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Limite absurdamente pequeno responde o mesmo erro de validação")
    void limiteAbsurdo() {
        salario("1000.00");

        assertThatThrownBy(() -> service.panel(EMAIL, 6, new BigDecimal("1E-2147483647")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Limite inválido");
    }

    @Test
    @DisplayName("Sem parâmetro: seis meses a partir do mês de hoje na zona financeira")
    void padrao() {
        CommitmentsResponse r = service.panel(EMAIL, null, null);

        assertThat(r.months()).hasSize(6);
        assertThat(r.months().get(0).month()).isEqualTo("2026-11");
        assertThat(r.thresholdPct()).isEqualByComparingTo("40");
    }

    // ------------------------------------------------------------------
    // extrato, séries e renda de teste
    // ------------------------------------------------------------------

    private CommitmentsResponse painel(int meses) {
        return service.panel(user, HOJE, meses, QUARENTA);
    }

    private static List<String> parcelas(CommitmentsResponse r) {
        return r.months().stream().map(m -> m.installments().toPlainString()).toList();
    }

    private static List<String> dividas(CommitmentsResponse r) {
        return r.months().stream().map(m -> m.debts().toPlainString()).toList();
    }

    private static List<String> totais(CommitmentsResponse r) {
        return r.months().stream().map(m -> m.total().toPlainString()).toList();
    }

    private void gasto(String descricao, String dia, String valor) {
        transactionRepository.save(BankTransaction.builder()
                .user(user).transactionId(UUID.randomUUID().toString()).type("DEBIT")
                .amount(new BigDecimal(valor).negate()).description(descricao)
                .date(LocalDate.parse(dia).atTime(12, 0).atOffset(ZoneOffset.UTC))
                .build());
    }

    /** Uma cobrança por mês até {@code ultima}, e a varredura que a reconhece. */
    private void mensal(String descricao, String ultima, String... valores) {
        for (int i = 0; i < valores.length; i++) {
            gasto(descricao, mesesAntes(ultima, valores.length - 1 - i), valores[i]);
        }
        detection.detectByUserId(user.getId());
    }

    /**
     * O mesmo, com a parcela numerada: {@code numero} é a da última cobrança. A
     * varredura roda também antes dela, como na vida real — por isso o nome da
     * série guarda o número de uma parcela antiga.
     */
    private void numerada(String modelo, int numero, String ultima, String... valores) {
        gasto(String.format(modelo, numero - valores.length), mesesAntes(ultima, valores.length), valores[0]);
        for (int i = 0; i < valores.length; i++) {
            int antes = valores.length - 1 - i;
            if (antes == 0) detection.detectByUserId(user.getId());
            gasto(String.format(modelo, numero - antes), mesesAntes(ultima, antes), valores[i]);
        }
        detection.detectByUserId(user.getId());
        assertThat(seriesRepository.findAllByUserId(user.getId())).isNotEmpty();
    }

    /** Parcelas mensais numeradas até {@code numero}, e a varredura. */
    private void mensalNumerada(String modelo, int numero, String ultima, String... valores) {
        for (int i = 0; i < valores.length; i++) {
            int antes = valores.length - 1 - i;
            gasto(String.format(modelo, numero - antes), mesesAntes(ultima, antes), valores[i]);
        }
        detection.detectByUserId(user.getId());
    }

    /** Uma compra por semana até {@code ultima}, e a varredura. */
    private void semanal(String descricao, String ultima, int semanas, String valor) {
        for (int antes = semanas - 1; antes >= 0; antes--) {
            gasto(descricao, LocalDate.parse(ultima).minusWeeks(antes).toString(), valor);
        }
        detection.detectByUserId(user.getId());
    }

    private static String[] vezes(int quantas, String valor) {
        return Collections.nCopies(quantas, valor).toArray(String[]::new);
    }

    /** A cadência que a varredura deu à única série do extrato. */
    private RecurringSeries.Cadence cadencia() {
        List<RecurringSeries> series = seriesRepository.findAllByUserId(user.getId());
        assertThat(series).hasSize(1);
        return series.get(0).getCadence();
    }

    private static String mesesAntes(String dia, int meses) {
        return LocalDate.parse(dia).minusMonths(meses).toString();
    }

    private void agendar(String nome, String valor) {
        recurringSeriesService.create(EMAIL, new CreateRecurringSeriesRequest(nome, "EXPENSE", "MONTHLY",
                20, new BigDecimal(valor), null, null, null, null, null));
    }

    private void salario(String valor) {
        fonte(IncomeSource.Kind.SALARY, valor, true);
    }

    private IncomeSource fonte(IncomeSource.Kind kind, String valor, boolean confirmada) {
        return incomeSourceRepository.saveAndFlush(IncomeSource.builder().user(user).kind(kind)
                .name(kind.name()).expectedAmount(valor != null ? new BigDecimal(valor) : null)
                .confirmed(confirmada).active(true).build());
    }

    private void medido(IncomePatternResponse.SourcePattern... fontes) {
        when(incomePatternService.analyze(EMAIL)).thenReturn(
                new IncomePatternResponse("READY", null, HOJE, List.of(fontes), null, null, null));
    }
}
