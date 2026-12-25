package br.com.economize.service.ai;

/**
 * Tudo o que uma chamada de IA precisa saber, já resolvido: para onde ir, com
 * qual modelo e com qual chave.
 *
 * <p><b>O {@code toString} é sobrescrito e isso não é estilo, é requisito.</b>
 * Record gera um toString com TODOS os componentes — e este carrega uma chave em
 * claro. Bastaria um {@code log.debug("target={}", target)} distraído, ou a
 * inclusão do objeto numa mensagem de exceção, para o segredo do usuário ir
 * parar no log estruturado. Aqui ele nunca vai.
 *
 * @param server ajustes que só a chave do servidor manda; nulo quando a chave é
 *               do usuário
 */
public record AiCallTarget(AiProvider provider, String model, String endpoint,
                           String apiKey, Integer maxTokens, ServerOptions server) {

    /**
     * {@code reasoningEffort} nulo não é enviado. Em branco vale nulo: a variável
     * de ambiente pode existir vazia.
     */
    public record ServerOptions(double temperature, String reasoningEffort) {

        public ServerOptions {
            reasoningEffort = reasoningEffort == null || reasoningEffort.isBlank() ? null : reasoningEffort;
        }
    }

    /** Chamada na chave do usuário. */
    public AiCallTarget(AiProvider provider, String model, String endpoint, String apiKey, Integer maxTokens) {
        this(provider, model, endpoint, apiKey, maxTokens, null);
    }

    public boolean userOwned() {
        return server == null;
    }

    /** Nome para o log, sem segredo. */
    String label() {
        return userOwned() ? provider.name() : "do servidor";
    }

    @Override
    public String toString() {
        return "AiCallTarget[provider=" + provider + ", model=" + model + ", chave=oculta]";
    }
}
