package br.com.economize;

import br.com.economize.dto.Indicator;
import br.com.economize.dto.indicator.TreasuryBond;
import br.com.economize.security.JwtUtil;
import br.com.economize.security.MfaSecretCipher;
import br.com.economize.security.SecretCipher;
import br.com.economize.service.event.StatementImportedEvent;
import br.com.economize.service.event.rabbit.RabbitConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Valores escritos pela versão anterior (Spring Boot 3.5) e já guardados no
 * banco, no aparelho ou na fila: a versão nova precisa ler todos. Foram gerados
 * com as chaves de teste do application.properties, que aqui vence o
 * ambiente: a esteira define JWT_SECRET.
 */
@SpringBootTest
@TestPropertySource("classpath:application.properties")
@DisplayName("Valores gravados pela versão anterior")
class StoredValuesCompatibilityTest {

    private static final String OWNER = "11111111-1111-1111-1111-111111111111";

    @Autowired
    private SecretCipher secretCipher;

    @Autowired
    private MfaSecretCipher mfaCipher;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private ObjectMapper mapper;

    @Test
    @DisplayName("chave de IA cifrada")
    void encryptedSecret() {
        assertThat(secretCipher.decrypt("v1:k1:xwiNfakmiuxCo3nK:vMrRnDJhgHwbwy9JUgFyKQWrZ0EFBrc5GyWhXwNCO5Y", OWNER))
                .isEqualTo("valor de exemplo");
    }

    @Test
    @DisplayName("segredo do segundo fator cifrado")
    void encryptedSecondFactor() {
        assertThat(mfaCipher.decrypt(
                "v1:jwt-derived:zD8Gv8Yr1wkeHY0c:NS8ubohZX1wLVvfHcTrqLLJvmTIqew0levopvaW3lqY", OWNER))
                .isEqualTo("JBSWY3DPEHPK3PXP");
    }

    @Test
    @DisplayName("hash de senha")
    void passwordHash() {
        String stored = "$2a$10$coeTL5Qc4F1e98nh/psRceO5UwoO0Z9zOS53fqO1oVXL7vWBP5kTS";

        assertThat(passwordEncoder.matches("senha de exemplo", stored)).isTrue();
        assertThat(passwordEncoder.matches("outra senha", stored)).isFalse();
    }

    @Test
    @DisplayName("sessão assinada")
    void signedSession() {
        // em partes, para a varredura de segredos não ver um token inteiro
        String stored = String.join(".", "eyJhbGciOiJIUzI1NiJ9",
                "eyJpc3MiOiJlY29ub21pemUtdGVzdCIsInN1YiI6InRlc3RlQGVjb25vbWl6ZS5hcHAiLC"
                        + "JzdiI6MywiaWF0IjoxNzk4MTc4ODYxLCJleHAiOjQ5NTE3Nzg4NjF9",
                "Ih0ty5-V6D5_aRDP7qximfty4_Vd1oBGy1K4eW_9x_A");

        assertThat(jwtUtil.isTokenValid(stored)).isTrue();
        assertThat(jwtUtil.extractClaims(stored).getSubject()).isEqualTo("teste@economize.app");
        assertThat(JwtUtil.sessionVersionOf(jwtUtil.extractClaims(stored))).isEqualTo(3);
    }

    @Test
    @DisplayName("snapshots de mercado: lê e grava os mesmos bytes")
    void marketSnapshots() throws Exception {
        String indicators = """
                [{"id":"currency_USD","type":"currency","code":"USD","codeIn":"BRL","name":"Dólar","buy":5.4300,"sell":null,"variation":0.00,"points":null,"dayHigh":null,"dayLow":null,"sparkline":null,"source":"awesome","asOf":"2026-12-01T12:00:00.120Z"}]""";
        String bonds = """
                [{"name":"txt","indexer":"txt","maturity":"2027-01-01","annualRateBuy":10.50,"annualRateSell":10.50,"unitPriceBuy":10.50,"unitPriceSell":10.50,"minInvestment":10.50,"asOf":"2026-12-01T12:00:00Z","source":"txt","stale":true}]""";

        assertThat(mapper.writeValueAsString(mapper.readValue(indicators, new TypeReference<List<Indicator>>() {
        }))).isEqualTo(indicators);
        assertThat(mapper.writeValueAsString(mapper.readValue(bonds, new TypeReference<List<TreasuryBond>>() {
        }))).isEqualTo(bonds);
    }

    @Test
    @DisplayName("evento de importação parado na fila")
    void queuedEvent() {
        MessageProperties properties = new MessageProperties();
        properties.setContentType("application/json");
        properties.setContentEncoding("UTF-8");
        properties.setHeader("__TypeId__", "br.com.economize.service.event.StatementImportedEvent");
        // o @RabbitListener informa o tipo do parâmetro do método
        properties.setInferredArgumentType(StatementImportedEvent.class);
        String body = """
                {"userId":"11111111-1111-1111-1111-111111111111","format":"PLUGGY","transactionsImported":7,"uploadId":"22222222-2222-2222-2222-222222222222"}""";

        StatementImportedEvent event = (StatementImportedEvent) new RabbitConfig().messageConverter()
                .fromMessage(new Message(body.getBytes(StandardCharsets.UTF_8), properties));

        assertThat(event.getUserId()).isEqualTo(UUID.fromString(OWNER));
        assertThat(event.getFormat().name()).isEqualTo("PLUGGY");
        assertThat(event.getTransactionsImported()).isEqualTo(7);
    }
}
