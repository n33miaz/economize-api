package br.com.economize.repository;

import br.com.economize.model.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@DisplayName("Busca da conta pelo e-mail digitado")
class UserRepositoryTest {

    @Autowired
    private UserRepository users;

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
    @DisplayName("coringa de LIKE no e-mail é texto comum")
    void wildcardsAreLiteral() {
        store("ana@economize.dev");

        assertThat(users.findForSignIn("%@economize.dev")).isEmpty();
        assertThat(users.findForSignIn("an_@economize.dev")).isEmpty();
    }
}
