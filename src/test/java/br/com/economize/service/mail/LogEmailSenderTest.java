package br.com.economize.service.mail;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("LogEmailSender: o log não carrega o e-mail inteiro")
class LogEmailSenderTest {

    private static final String EMAIL = "ana.teste@economize.dev";

    private final Logger logger = (Logger) LoggerFactory.getLogger(LogEmailSender.class);
    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();
    private final LogEmailSender sender = new LogEmailSender();
    private Level previousLevel;

    @BeforeEach
    void capture() {
        previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        captured.start();
        logger.addAppender(captured);
    }

    @AfterEach
    void release() {
        logger.detachAppender(captured);
        logger.setLevel(previousLevel);
    }

    @Test
    @DisplayName("aviso de segurança sai com o e-mail mascarado e a mensagem inteira")
    void securityAlertMasksTheEmail() {
        sender.sendSecurityAlert(EMAIL, "acesso de rede diferente");

        assertThat(captured.list).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
                .doesNotContain(EMAIL)
                .contains("a***@economize.dev", "acesso de rede diferente"));
    }

    @Test
    @DisplayName("recuperação de senha sai com o e-mail mascarado, inclusive em DEBUG")
    void passwordResetMasksTheEmail() {
        sender.sendPasswordResetEmail(EMAIL, "https://app.test/reset-password?token=abc");

        assertThat(captured.list).hasSize(2).allSatisfy(event -> assertThat(event.getFormattedMessage())
                .doesNotContain(EMAIL)
                .contains("a***@economize.dev"));
    }
}
