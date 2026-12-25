package br.com.economize.repository;

import br.com.economize.model.BankTransaction;
import br.com.economize.model.Report;
import br.com.economize.model.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Relatórios do mesmo período empatam na data de início, e a lista sai página a
 * página: sem uma última chave que não empata, uma linha pode se repetir numa
 * página e outra não aparecer em nenhuma.
 */
@DataJpaTest
@DisplayName("Ordem das páginas quando a primeira chave empata")
class TiedPageOrderTest {

    /** Com oito ids sorteados, acertar a ordem por sorte é 1 em 40 mil. */
    private static final int LINHAS = 8;
    private static final int PAGINA = 3;
    private static final OffsetDateTime INSTANTE = OffsetDateTime.of(2026, 7, 1, 0, 0, 0, 0, ZoneOffset.UTC);

    @Autowired
    private ReportRepository reports;
    @Autowired
    private BankTransactionRepository transactions;
    @Autowired
    private TestEntityManager em;

    private User dono;

    @BeforeEach
    void setUp() {
        dono = em.persist(User.builder().name("Dono").email("dono@economize.test").password("x")
                .createdAt(INSTANTE).build());
    }

    @Test
    @DisplayName("Relatórios do mesmo período: o gerado por último vem primeiro, em toda página")
    void relatoriosPorGeracao() {
        List<UUID> gerados = relatorios();
        for (int i = 0; i < LINHAS; i++) {
            gerarEm(gerados.get(i), INSTANTE.plusMinutes(i));
        }
        List<UUID> esperado = new ArrayList<>(gerados);
        Collections.reverse(esperado);

        conferirPaginas(esperado);
    }

    @Test
    @DisplayName("Relatórios gerados no mesmo instante saem por id, sem repetir nem faltar")
    void relatoriosPorId() {
        List<UUID> gerados = relatorios();
        gerados.forEach(id -> gerarEm(id, INSTANTE));

        conferirPaginas(porId(gerados));
    }

    @Test
    @DisplayName("Débitos de mesmo valor e mesmo instante saem por id")
    void debitosEmpatados() {
        List<UUID> gravados = IntStream.range(0, LINHAS).mapToObj(i -> em.persist(BankTransaction.builder()
                .user(dono).transactionId("ext-" + i).type("DEBIT").amount(new BigDecimal("-10.00"))
                .description("Pagamento").date(INSTANTE).build()).getId()).toList();
        em.flush();

        assertThat(transactions.findUnmarkedByAmountInWindow(dono.getId(), new BigDecimal("-10.00"),
                INSTANTE, INSTANTE.plusDays(1))).extracting(BankTransaction::getId).isEqualTo(porId(gravados));
    }

    // ----------------------------------------------------------------- apoio

    private void conferirPaginas(List<UUID> esperado) {
        assertThat(todas(pagina -> reports.findByUserIdOrderByStartDateDesc(dono.getId(), pagina)))
                .isEqualTo(esperado);
        assertThat(todas(pagina -> reports.findByUserIdAndPeriodOrderByStartDateDesc(
                dono.getId(), Report.Period.MONTHLY, pagina))).isEqualTo(esperado);
    }

    /** Lê como o aplicativo lê: uma página depois da outra, até a última. */
    private static List<UUID> todas(Function<Pageable, Page<Report>> consulta) {
        List<UUID> vistas = new ArrayList<>();
        Pageable pagina = PageRequest.of(0, PAGINA);
        while (pagina.isPaged()) {
            Page<Report> lida = consulta.apply(pagina);
            assertThat(lida.getTotalElements()).isEqualTo(LINHAS);
            lida.forEach(relatorio -> vistas.add(relatorio.getId()));
            pagina = lida.nextPageable();
        }
        return vistas;
    }

    private List<UUID> relatorios() {
        List<UUID> ids = IntStream.range(0, LINHAS).mapToObj(i -> em.persist(Report.builder().user(dono)
                .period(Report.Period.MONTHLY).startDate(INSTANTE).endDate(INSTANTE.plusMonths(1))
                .totalIncome(BigDecimal.TEN).totalExpense(BigDecimal.ONE).build()).getId()).toList();
        em.flush();
        return ids;
    }

    /** O carimbo é posto pela entidade ao gravar: só o SQL direto consegue escolhê-lo. */
    private void gerarEm(UUID id, OffsetDateTime instante) {
        em.getEntityManager().createNativeQuery("update reports set created_at = :instante where id = :id")
                .setParameter("instante", instante).setParameter("id", id).executeUpdate();
    }

    /** Como o banco ordena UUID: byte a byte, igual ao texto. O compareTo do Java tem sinal. */
    private static List<UUID> porId(List<UUID> ids) {
        return ids.stream().sorted(Comparator.comparing(UUID::toString)).toList();
    }
}
