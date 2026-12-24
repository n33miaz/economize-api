package br.com.economize.service.privacy;

import br.com.economize.model.User;
import br.com.economize.repository.UserRepository;
import br.com.economize.security.SessionVersionService;
import br.com.economize.service.MfaService;
import br.com.economize.service.connector.pluggy.PluggyItemRevoker;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Exclusão da própria conta: confere quem pede, apaga numa transação e, depois
 * do commit, desfaz as conexões no Pluggy.
 *
 * <p><b>Senha, depois segundo fator.</b> Mesmo critério do "desligar 2FA": quem
 * está com o celular desbloqueado na mão tem a sessão aberta, mas não a senha.
 * O código vem depois porque conferi-lo GASTA o passo do TOTP (ou risca um
 * código de recuperação) — uma senha errada não pode queimar um código.
 *
 * <p><b>Pluggy fora da transação e sem poder falhar a exclusão.</b> Apagar o
 * item lá revoga o consentimento bancário; se o agregador estiver fora, a
 * conta some daqui do mesmo jeito (o item órfão expira lá por inatividade) —
 * a mesma regra do desvincular de uma conexão só.
 */
@Service
public class AccountPrivacyService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final MfaService mfaService;
    private final SessionVersionService sessionVersionService;
    private final AccountDataEraser eraser;
    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final TransactionTemplate transaction;
    private final ObjectProvider<PluggyItemRevoker> pluggyRevoker;

    public AccountPrivacyService(UserRepository userRepository,
                                 PasswordEncoder passwordEncoder,
                                 MfaService mfaService,
                                 SessionVersionService sessionVersionService,
                                 AccountDataEraser eraser,
                                 NamedParameterJdbcTemplate jdbc,
                                 EntityManager entityManager,
                                 PlatformTransactionManager transactionManager,
                                 ObjectProvider<PluggyItemRevoker> pluggyRevoker) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.mfaService = mfaService;
        this.sessionVersionService = sessionVersionService;
        this.eraser = eraser;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.transaction = new TransactionTemplate(transactionManager);
        this.pluggyRevoker = pluggyRevoker;
    }

    public void deleteAccount(String email, String password, String code) {
        List<String> pluggyItemIds = transaction.execute(status -> {
            User user = userRepository.findByEmail(email)
                    .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado"));
            if (password == null || !passwordEncoder.matches(password, user.getPassword())) {
                throw new IllegalArgumentException("Senha incorreta");
            }
            // antes do código: a recusa da casa não pode gastar um código do autenticador
            eraser.requireNoHouseholdToOrphan(user.getId());
            if (mfaService.isEnabledFor(user)) {
                if (code == null || code.isBlank()) {
                    throw new IllegalArgumentException("Informe o código do segundo fator");
                }
                if (!mfaService.verify(user, code.trim())) {
                    throw new IllegalArgumentException("Código do segundo fator inválido");
                }
            }
            MapSqlParameterSource owner = new MapSqlParameterSource("uid", user.getId());
            // trava a conta antes de ler as conexões: o registro de um banco
            // espera aqui pela FK e, depois do commit, revoga o próprio item.
            // Tem de ser "for update": "for no key update" não segura a FK. E vem
            // depois das travas da casa, na mesma ordem em que um convite novo
            // trava casa e conta
            jdbc.queryForList("select id from users where id = :uid for update", owner, UUID.class);
            List<String> itemIds = jdbc.queryForList(
                    "select item_id from pluggy_items where user_id = :uid", owner, String.class);
            // descarta o cache de versão da sessão depois do commit: sem isso o
            // token seguiria valendo até 30 s depois da conta sumir
            sessionVersionService.revokeAll(user);
            // explícito, mesmo com o revokeAll já descartando: a exclusão não
            // pode depender de um efeito colateral para o token deixar de valer
            sessionVersionService.forget(user.getEmail());
            // o que o JPA tem pendente (o código de recuperação riscado, a
            // versão da sessão) vai ao banco ANTES do SQL apagar as linhas; e o
            // contexto esquece as entidades, para o commit não tentar regravar
            // linha que não existe mais
            entityManager.flush();
            entityManager.clear();
            eraser.eraseAll(user.getId());
            return itemIds;
        });
        // sem o conector ligado não há bean, nem o que revogar
        pluggyRevoker.ifAvailable(revoker -> revoker.revoke(pluggyItemIds));
    }
}
