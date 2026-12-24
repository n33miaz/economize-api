package br.com.economize.repository;

import br.com.economize.model.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserRepository extends JpaRepository<User, UUID> {
    Optional<User> findByEmail(String email);

    /**
     * Todas as contas com este e-mail, sem distinguir maiúsculas nem os espaços
     * em volta, dos dois lados: conta antiga pode ter sido gravada com eles.
     */
    @Query("select u from User u where upper(trim(u.email)) = upper(trim(:email))")
    List<User> findAllBySimilarEmail(@Param("email") String email);

    /**
     * A conta de quem DIGITOU o e-mail (login e recuperação de senha): vale a
     * correspondência exata com o e-mail gravado (como foi digitado e, depois,
     * sem os espaços em volta); sem ela, a que ignora maiúsculas e espaços em
     * volta, desde que seja uma só. Contas antigas que diferem apenas nisso
     * continuam separadas, e entre duas candidatas não se escolhe por ninguém.
     *
     * <p>Uma consulta só, haja conta ou não. Quem já tem o e-mail gravado (o do
     * token) continua em {@link #findByEmail(String)}.
     */
    default Optional<User> findForSignIn(String typedEmail) {
        String email = typedEmail.strip();
        List<User> matches = findAllBySimilarEmail(email);
        return matches.stream().filter(user -> typedEmail.equals(user.getEmail())).findFirst()
                .or(() -> matches.stream().filter(user -> email.equals(user.getEmail())).findFirst())
                .or(() -> matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty());
    }

    /**
     * Só a versão da sessão, sem carregar a entidade: é a consulta que o filtro
     * de autenticação faz quando o cache não tem a resposta.
     */
    @Query("select u.sessionVersion from User u where u.email = :email")
    Optional<Integer> findSessionVersionByEmail(@Param("email") String email);

    /** O que o filtro confere num token: a versão da sessão e quando a conta nasceu. */
    interface SessionStampView {
        int getVersion();

        OffsetDateTime getCreatedAt();
    }

    /**
     * A consulta do filtro de autenticação quando o cache não sabe: versão e
     * criação da conta numa linha só, sem carregar a entidade.
     */
    @Query("select u.sessionVersion as version, u.createdAt as createdAt from User u where u.email = :email")
    Optional<SessionStampView> findSessionStampByEmail(@Param("email") String email);

    /**
     * Soma 1 na versão da sessão no próprio banco. SQL nativo e atômico de
     * propósito: ler, somar e salvar a entidade perderia uma revogação
     * concorrente, e a coluna é {@code updatable = false} no mapeamento (ver
     * {@link User#getSessionVersion()}).
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "update users set session_version = session_version + 1 where id = :id", nativeQuery = true)
    int incrementSessionVersion(@Param("id") UUID id);
}
