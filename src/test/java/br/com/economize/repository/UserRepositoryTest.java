package br.com.economize.repository;

import br.com.economize.model.User;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@DisplayName("Busca da conta pelo e-mail digitado")
class UserRepositoryTest {

    @Autowired
    private UserRepository users;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private User store(String email) {
        return users.saveAndFlush(User.builder().name("Ana").email(email).password("hash").build());
    }

    @Test
    @DisplayName("acha a única conta com outras maiúsculas e com espaços em volta")
    void findsTheOnlyMatchIgnoringCase() {
        User stored = store("Ana@economize.dev");

        assertThat(users.findForSignIn(" aNA@Economize.dev ")).contains(stored);
    }

    @Test
    @DisplayName("com duas contas parecidas, só a correspondência exata vale")
    void prefersTheExactMatchAndRefusesToGuess() {
        User upper = store("Ana@economize.dev");
        User lower = store("ana@economize.dev");

        assertThat(users.findForSignIn("Ana@economize.dev")).contains(upper);
        assertThat(users.findForSignIn("ana@economize.dev")).contains(lower);
        assertThat(users.findForSignIn("ANA@economize.dev")).isEmpty();
    }

    @Test
    @DisplayName("acha a conta gravada com espaço em volta, digitada com ou sem ele")
    void findsTheAccountStoredWithSpaces() {
        User stored = store(" Ana@economize.dev ");

        assertThat(users.findForSignIn("ana@economize.dev")).contains(stored);
        assertThat(users.findForSignIn("Ana@economize.dev ")).contains(stored);
        assertThat(users.findForSignIn(" Ana@economize.dev ")).contains(stored);
    }

    @Test
    @DisplayName("contas que só diferem no espaço: cada uma com o e-mail como foi gravado")
    void prefersTheExactStoredValueWithSpaces() {
        User plain = store("ana@economize.dev");
        User spaced = store("ana@economize.dev ");

        assertThat(users.findForSignIn("ana@economize.dev")).contains(plain);
        assertThat(users.findForSignIn("ana@economize.dev ")).contains(spaced);
        assertThat(users.findForSignIn("ANA@economize.dev")).isEmpty();
    }

    @Test
    @DisplayName("espaço digitado a mais não desfaz a correspondência exata")
    void typedSpacesKeepTheExactMatch() {
        User lower = store("ana@economize.dev");
        store("Ana@economize.dev");

        assertThat(users.findForSignIn("ana@economize.dev ")).contains(lower);
    }

    @Test
    @DisplayName("uma consulta só, com conta, sem conta ou com espaço")
    void alwaysRunsASingleQuery() {
        store("ana@economize.dev");
        store("bia@economize.dev ");
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        try {
            for (String typed : List.of("ana@economize.dev", "bia@economize.dev", "ninguem@economize.dev")) {
                statistics.clear();
                users.findForSignIn(typed);
                assertThat(statistics.getPrepareStatementCount()).as(typed).isEqualTo(1);
            }
        } finally {
            statistics.setStatisticsEnabled(false);
        }
    }

    @Test
    @DisplayName("coringa de LIKE no e-mail é texto comum")
    void wildcardsAreLiteral() {
        store("ana@economize.dev");

        assertThat(users.findForSignIn("%@economize.dev")).isEmpty();
        assertThat(users.findForSignIn("an_@economize.dev")).isEmpty();
    }
}
