package br.com.economize.service.ai;

import br.com.economize.dto.ai.ChatTurn;
import br.com.economize.model.User;
import br.com.economize.model.UserAiSettings;
import br.com.economize.repository.UserAiSettingsRepository;
import br.com.economize.security.SecretCipher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Decide COM QUAL chave e para QUAL provedor cada chamada de IA sai — EC-107.
 *
 * <p>A regra tem três casos e nenhum deles é silencioso:
 * <ol>
 *   <li><b>O usuário cadastrou chave própria</b> → a chamada sai nela, para o
 *   provedor e o modelo que ele escolheu.</li>
 *   <li><b>O usuário não cadastrou nada</b> → cai na chave do servidor, no
 *   endereço e no modelo de {@code spring.ai.openai.*}.</li>
 *   <li><b>O usuário cadastrou e a chave não pode ser lida</b> (chave-mestra
 *   trocada ou ausente) → <b>erro honesto</b>. Não cai na chave do servidor: ele
 *   escolheu para onde os dados financeiros dele deveriam ir, e trocar esse
 *   destino em silêncio — mandando o extrato para o provedor do dono do deploy e
 *   gastando o dinheiro dele — seria pior do que falhar dizendo o que houve.</li>
 * </ol>
 */
@Slf4j
@Service
public class AiChatCallerFactory {

    private final UserAiSettingsRepository repository;
    private final SecretCipher cipher;
    private final AiProviderProperties properties;
    private final OpenAiCompatibleChatClient httpClient;
    private final AiCallTarget serverTarget;
    private final boolean serverKeyConfigured;

    /**
     * O valor que {@code spring.ai.openai.api-key} assume quando a variável de
     * ambiente não existe. Não é segredo, é sentinela: o contexto sobe com ela, e
     * esta classe garante que ninguém chama o provedor com ela.
     */
    public static final String SERVER_KEY_PLACEHOLDER = "nao-configurada";

    public AiChatCallerFactory(UserAiSettingsRepository repository,
                               SecretCipher cipher,
                               AiProviderProperties properties,
                               OpenAiCompatibleChatClient httpClient,
                               @Value("${spring.ai.openai.base-url}") String serverBaseUrl,
                               @Value("${spring.ai.openai.chat.completions-path:/chat/completions}") String serverPath,
                               @Value("${spring.ai.openai.chat.options.model:}") String serverModel,
                               @Value("${spring.ai.openai.chat.options.temperature:0.7}") double serverTemperature,
                               @Value("${spring.ai.openai.chat.options.reasoning-effort:#{null}}") String serverEffort,
                               @Value("${spring.ai.openai.api-key:}") String serverApiKey) {
        this.repository = repository;
        this.cipher = cipher;
        this.properties = properties;
        this.httpClient = httpClient;
        String serverEndpoint = serverBaseUrl.replaceAll("/+$", "")
                + (serverPath.startsWith("/") ? "" : "/") + serverPath;
        AiProviderProperties.requireAbsoluteUrl("spring.ai.openai.base-url", serverEndpoint);
        this.serverTarget = new AiCallTarget(null, serverModel, serverEndpoint, serverApiKey, null,
                new AiCallTarget.ServerOptions(serverTemperature, serverEffort));
        this.serverKeyConfigured = serverApiKey != null
                && !serverApiKey.isBlank()
                && !SERVER_KEY_PLACEHOLDER.equals(serverApiKey.trim());
        if (!serverKeyConfigured) {
            log.warn("Sem chave de IA do servidor: o assistente só responde a quem cadastrar a própria chave");
        }
    }

    /** O deploy tem chave própria para o provedor? Sem ela, só o caminho BYOK existe. */
    public boolean serverKeyConfigured() {
        return serverKeyConfigured;
    }

    /**
     * @param serverFallbackAllowed o chamador aceita rodar na chave do servidor?
     *                              O assistente aceita (é o comportamento de
     *                              hoje); a categorização só aceita quando a
     *                              flag {@code economize.ai.categorization.enabled}
     *                              está ligada, porque ali quem paga é o dono do
     *                              deploy e a decisão é dele
     * @return vazio quando não há IA aplicável para este usuário
     * @throws IllegalArgumentException a configuração existe e está ilegível — o
     *                                  usuário precisa recadastrar (vira 400)
     */
    public Optional<AiChatCaller> resolve(User user, boolean serverFallbackAllowed) {
        // Antes de qualquer consulta: numa instalação sem cofre, nenhuma chave
        // própria é legível, então quando o chamador também não aceita a chave do
        // servidor não existe caminho nenhum e não há o que perguntar ao banco.
        // É o estado da instalação padrão (flag desligada, SECRET_ENCRYPTION_KEY
        // vazia), e é o que devolve a importação ao custo que ela tinha antes de
        // o AiCategorySuggester deixar de ser condicional: zero consulta.
        if (!serverFallbackAllowed && !cipher.isAvailable()) {
            return Optional.empty();
        }
        Optional<UserAiSettings> settings = repository.findByUserId(user.getId());
        if (settings.isEmpty()) {
            // A chave do servidor só é caminho quando existe de fato: com a
            // sentinela no lugar dela, chamar o provedor renderia um 401 vestido
            // de resposta do assistente
            return serverFallbackAllowed && serverKeyConfigured
                    ? Optional.of(new TargetCaller(serverTarget, null))
                    : Optional.empty();
        }
        return Optional.of(new TargetCaller(targetFor(user, settings.get()), properties.getTimeout()));
    }

    /**
     * Monta o destino a partir da linha do banco, decifrando a chave. A chave
     * fica viva apenas dentro do {@link AiCallTarget} que a chamada consome — não
     * há cache de texto em claro em lugar nenhum.
     */
    public AiCallTarget targetFor(User user, UserAiSettings settings) {
        String apiKey;
        try {
            apiKey = cipher.decrypt(settings.getApiKeyCipher(), user.getId().toString());
        } catch (SecretCipher.Unreadable e) {
            // a mensagem do cofre nomeia a chave-mestra e o tipo da falha, nunca
            // conteúdo — pode ir para o log
            log.warn("Chave de IA do usuário não pôde ser decifrada: {}", e.getMessage());
            throw new IllegalArgumentException(
                    "Sua chave de IA não pôde ser lida com a configuração atual do servidor. "
                            + "Cadastre a chave novamente nas opções de IA.");
        }
        AiProviderProperties.ProviderConfig config = properties.get(settings.getProvider());
        // modelo APOSENTADO pelo provedor (lista retired-models) cai no padrão
        // em vez de render 404 em todo chat — ver ProviderConfig.modelOrDefault
        String model = config.modelOrDefault(settings.getModel());
        if (!model.equals(settings.getModel())) {
            log.warn("Modelo de IA salvo está aposentado: provedor={} salvo={} usando={}",
                    settings.getProvider(), settings.getModel(), model);
        }
        return new AiCallTarget(settings.getProvider(), model,
                config.endpoint(), apiKey, config.maxTokens());
    }

    private class TargetCaller implements AiChatCaller {

        private final AiCallTarget target;
        private final Duration timeout;

        TargetCaller(AiCallTarget target, Duration timeout) {
            this.target = target;
            this.timeout = timeout;
        }

        @Override
        public String complete(String systemPrompt, List<ChatTurn> history, String userPrompt) {
            return httpClient.complete(target, systemPrompt, history, userPrompt, timeout);
        }

        @Override
        public boolean userOwned() {
            return target.userOwned();
        }

        @Override
        public String describe() {
            if (target.userOwned()) {
                return "chave do usuário / " + target.provider() + " / " + target.model();
            }
            return "chave do servidor" + (target.model().isBlank() ? "" : " / " + target.model());
        }
    }
}
