package br.com.economize.service.ai;

import br.com.economize.model.User;
import br.com.economize.model.UserAiSettings;
import br.com.economize.repository.UserAiSettingsRepository;
import br.com.economize.security.SecretCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * De qual chave sai cada chamada de IA.
 *
 * <p>O {@link AiProviderProperties} vem INJETADO do contexto, não construído à
 * mão: as asserções sobre endpoint e teto de tokens precisam valer sobre o
 * catálogo que o Spring monta a partir das properties de teste. Construído à
 * mão, este arquivo já afirmou que a Anthropic tinha teto de tokens enquanto o
 * bean real, sobrescrito pelo ambiente, tinha nulo.
 */
@SpringBootTest
class AiChatCallerFactoryTest {

    private static final String KEY_1 = "dGVzdGUtZGUtY2hhdmUtbWVzdHJhLTMyLWJ5dGVzISE=";
    private static final String KEY_2 = "c2VndW5kYS1jaGF2ZS1tZXN0cmEtZGUtMzItYnl0ZXM=";
    private static final String CHAVE_DO_USUARIO = "sk-ant-chave-do-usuario-0987654321";

    @Autowired
    private AiProviderProperties properties;

    private UserAiSettingsRepository repository;
    private OpenAiCompatibleChatClient httpClient;
    private User user;

    @BeforeEach
    void setUp() {
        repository = mock(UserAiSettingsRepository.class);
        httpClient = mock(OpenAiCompatibleChatClient.class);
        user = User.builder().id(UUID.randomUUID()).email("dono@economize.app").build();
    }

    private AiChatCallerFactory factory(SecretCipher cipher) {
        return factory(cipher, "chave-do-servidor");
    }

    private AiChatCallerFactory factory(SecretCipher cipher, String serverApiKey) {
        return factory(cipher, serverApiKey, "https://example.test/server/", "/chat/completions");
    }

    private AiChatCallerFactory factory(SecretCipher cipher, String serverApiKey, String baseUrl, String path) {
        return new AiChatCallerFactory(repository, cipher, properties, httpClient, baseUrl, path,
                "gemini-3.5-flash", 0.7, "low", serverApiKey);
    }

    @ParameterizedTest
    @CsvSource({
            "https://example.test/openai,  chat/completions",
            "https://example.test/openai,  /chat/completions",
            "https://example.test/openai/, chat/completions",
            "https://example.test/openai/, /chat/completions"
    })
    @DisplayName("Server address: base and path are joined by exactly one slash")
    void shouldJoinServerAddressWithOneSlash(String baseUrl, String path) {
        when(repository.findByUserId(user.getId())).thenReturn(Optional.empty());
        when(httpClient.complete(any(), anyString(), anyList(), anyString(), any())).thenReturn("ok");

        factory(new SecretCipher(KEY_1, "k1", ""), "server", baseUrl, path)
                .resolve(user, true).orElseThrow().complete("s", "u");

        ArgumentCaptor<AiCallTarget> target = ArgumentCaptor.forClass(AiCallTarget.class);
        verify(httpClient).complete(target.capture(), anyString(), anyList(), anyString(), any());
        assertThat(target.getValue().endpoint()).isEqualTo("https://example.test/openai/chat/completions");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "example.test/openai", "/openai", "ftp://example.test/openai", "https://exa mple.test",
            "https://"})
    @DisplayName("Server address: a base-url that is not an absolute http(s) address stops the startup")
    void shouldRejectInvalidServerAddressAtStartup(String baseUrl) {
        SecretCipher cipher = new SecretCipher(KEY_1, "k1", "");

        assertThatThrownBy(() -> factory(cipher, "server", baseUrl, "/chat/completions"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.ai.openai.base-url");
    }

    @Test
    @DisplayName("Sem GEMINI_API_KEY a sentinela ocupa o lugar da chave — e o caminho do servidor NÃO existe")
    void shouldNotOfferServerPathWithPlaceholderKey() {
        when(repository.findByUserId(user.getId())).thenReturn(Optional.empty());
        AiChatCallerFactory factory = factory(new SecretCipher(KEY_1, "k1", ""),
                AiChatCallerFactory.SERVER_KEY_PLACEHOLDER);

        // O assistente aceita cair no servidor, mas não há servidor onde cair:
        // chamar o provedor com a sentinela renderia um 401 vestido de resposta
        assertThat(factory.serverKeyConfigured()).isFalse();
        assertThat(factory.resolve(user, true)).isEmpty();
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("Chave em branco vale o mesmo que sentinela")
    void shouldTreatBlankServerKeyAsMissing() {
        AiChatCallerFactory factory = factory(new SecretCipher(KEY_1, "k1", ""), "   ");

        assertThat(factory.serverKeyConfigured()).isFalse();
    }

    @Test
    @DisplayName("Sem chave do servidor, quem tem a própria continua atendido — é o BYOK do EC-107")
    void shouldStillServeByokWithoutServerKey() {
        SecretCipher cipher = new SecretCipher(KEY_1, "k1", "");
        when(repository.findByUserId(user.getId()))
                .thenReturn(Optional.of(settingsWith(cipher, AiProvider.OPENAI, "gpt-4o-mini")));
        AiChatCallerFactory factory = factory(cipher, AiChatCallerFactory.SERVER_KEY_PLACEHOLDER);

        Optional<AiChatCaller> caller = factory.resolve(user, true);

        assertThat(caller).isPresent();
        assertThat(caller.get().userOwned()).isTrue();
    }

    private UserAiSettings settingsWith(SecretCipher cipher, AiProvider provider, String model) {
        String envelope = cipher.encrypt(CHAVE_DO_USUARIO, user.getId().toString());
        return UserAiSettings.builder()
                .user(user)
                .provider(provider)
                .model(model)
                .apiKeyCipher(envelope)
                .masterKeyId(SecretCipher.keyIdOf(envelope))
                .apiKeyLast4("4321")
                .build();
    }

    @Test
    @DisplayName("Sem chave própria, a chamada cai na chave do SERVIDOR — o caminho de antes do EC-107")
    void shouldFallBackToServerKey() {
        when(repository.findByUserId(user.getId())).thenReturn(Optional.empty());
        AiChatCallerFactory factory = factory(new SecretCipher(KEY_1, "k1", ""));

        Optional<AiChatCaller> caller = factory.resolve(user, true);

        assertThat(caller).isPresent();
        assertThat(caller.get().userOwned()).isFalse();
        assertThat(caller.get().describe()).contains("servidor").contains("gemini-3.5-flash");
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("Sem chave própria e sem permissão de usar a do servidor, não há IA — e nada é chamado")
    void shouldReturnEmptyWhenServerFallbackIsNotAllowed() {
        when(repository.findByUserId(user.getId())).thenReturn(Optional.empty());
        AiChatCallerFactory factory = factory(new SecretCipher(KEY_1, "k1", ""));

        assertThat(factory.resolve(user, false)).isEmpty();
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("Instalação sem cofre e sem fallback: nem consulta o banco — é a importação de quem não usa IA")
    void shouldNotEvenQueryWhenNoDoorIsOpen() {
        // flag do servidor desligada + SECRET_ENCRYPTION_KEY vazia = o estado da
        // instalação padrão. Antes de o suggester deixar de ser condicional isso
        // custava zero consulta, e precisa continuar custando
        AiChatCallerFactory factory = factory(new SecretCipher("", "k1", ""));

        assertThat(factory.resolve(user, false)).isEmpty();

        verifyNoInteractions(repository);
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("Sem cofre mas com fallback permitido, o assistente continua respondendo pelo servidor")
    void shouldStillServeTheAssistantWithoutVault() {
        when(repository.findByUserId(user.getId())).thenReturn(Optional.empty());
        AiChatCallerFactory factory = factory(new SecretCipher("", "k1", ""));

        Optional<AiChatCaller> caller = factory.resolve(user, true);

        assertThat(caller).isPresent();
        assertThat(caller.get().userOwned()).isFalse();
    }

    @Test
    @DisplayName("Com chave própria, a chamada sai nela e para o provedor/modelo escolhidos")
    void shouldUseUserKeyWhenPresent() {
        SecretCipher cipher = new SecretCipher(KEY_1, "k1", "");
        when(repository.findByUserId(user.getId()))
                .thenReturn(Optional.of(settingsWith(cipher, AiProvider.ANTHROPIC, "claude-sonnet-5")));
        when(httpClient.complete(any(), anyString(), anyList(), anyString(), any())).thenReturn("resposta");
        AiChatCallerFactory factory = factory(cipher);

        AiChatCaller caller = factory.resolve(user, true).orElseThrow();
        assertThat(caller.userOwned()).isTrue();
        assertThat(caller.complete("sistema", "pergunta")).isEqualTo("resposta");

        ArgumentCaptor<AiCallTarget> alvo = ArgumentCaptor.forClass(AiCallTarget.class);
        verify(httpClient).complete(alvo.capture(), anyString(), anyList(), anyString(), any(Duration.class));
        assertThat(alvo.getValue().provider()).isEqualTo(AiProvider.ANTHROPIC);
        assertThat(alvo.getValue().model()).isEqualTo("claude-sonnet-5");
        assertThat(alvo.getValue().apiKey()).isEqualTo(CHAVE_DO_USUARIO);
        // o alvo é montado a partir do catálogo do CONTEXTO: endpoint sobrescrito
        // pelo perfil de teste e teto de tokens vindo do default curado, os dois
        // ao mesmo tempo — é essa combinação que o mecanismo antigo destruía
        assertThat(alvo.getValue().endpoint()).isEqualTo("https://example.test/anthropic/chat/completions");
        assertThat(alvo.getValue().maxTokens()).isEqualTo(4096);
    }

    @Test
    @DisplayName("Modelo salvo aposentado (gemini-2.0-flash) sai no padrão do provedor, não em 404")
    void shouldUseProviderDefaultForRetiredSavedModel() {
        SecretCipher cipher = new SecretCipher(KEY_1, "k1", "");
        UserAiSettings stored = settingsWith(cipher, AiProvider.GEMINI, "gemini-2.0-flash");
        AiChatCallerFactory factory = factory(cipher);

        AiCallTarget alvo = factory.targetFor(user, stored);

        assertThat(alvo.model()).isEqualTo("gemini-3.5-flash");
        assertThat(stored.getModel()).isEqualTo("gemini-2.0-flash");
    }

    @Test
    @DisplayName("Modelo fora do catálogo mas não aposentado (claude-sonnet-4-5) segue sendo usado")
    void shouldKeepSavedModelThatIsOnlyOffTheList() {
        SecretCipher cipher = new SecretCipher(KEY_1, "k1", "");
        AiChatCallerFactory factory = factory(cipher);

        AiCallTarget alvo = factory.targetFor(user, settingsWith(cipher, AiProvider.ANTHROPIC, "claude-sonnet-4-5"));

        assertThat(alvo.model()).isEqualTo("claude-sonnet-4-5");
    }

    @Test
    @DisplayName("Provedor sem teto de tokens não inventa um")
    void shouldNotInventMaxTokensForOtherProviders() {
        SecretCipher cipher = new SecretCipher(KEY_1, "k1", "");
        when(repository.findByUserId(user.getId()))
                .thenReturn(Optional.of(settingsWith(cipher, AiProvider.OPENAI, "gpt-4o-mini")));
        AiChatCallerFactory factory = factory(cipher);

        AiCallTarget alvo = factory.targetFor(user, settingsWith(cipher, AiProvider.OPENAI, "gpt-4o-mini"));

        assertThat(alvo.maxTokens()).isNull();
        assertThat(alvo.endpoint()).isEqualTo("https://example.test/openai/chat/completions");
        assertThat(factory.resolve(user, false)).isPresent();
    }

    @Test
    @DisplayName("Chave própria ilegível é ERRO — jamais cai em silêncio na chave do servidor")
    void shouldFailInsteadOfSilentlyUsingTheServerKey() {
        SecretCipher original = new SecretCipher(KEY_1, "k1", "");
        when(repository.findByUserId(user.getId()))
                .thenReturn(Optional.of(settingsWith(original, AiProvider.OPENAI, "gpt-4o-mini")));

        // o ambiente subiu com outra chave-mestra e sem manter a antiga
        AiChatCallerFactory factory = factory(new SecretCipher(KEY_2, "k2", ""));

        assertThatThrownBy(() -> factory.resolve(user, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cadastre a chave novamente");
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("Nenhuma mensagem de erro do resolvedor carrega a chave do usuário")
    void resolveErrorShouldNotLeakTheKey() {
        SecretCipher original = new SecretCipher(KEY_1, "k1", "");
        when(repository.findByUserId(user.getId()))
                .thenReturn(Optional.of(settingsWith(original, AiProvider.OPENAI, "gpt-4o-mini")));
        AiChatCallerFactory factory = factory(new SecretCipher(KEY_2, "k2", ""));

        assertThatThrownBy(() -> factory.resolve(user, true))
                .hasMessageNotContaining(CHAVE_DO_USUARIO);
    }
}
