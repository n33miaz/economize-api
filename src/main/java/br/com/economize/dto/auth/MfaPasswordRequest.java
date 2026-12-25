package br.com.economize.dto.auth;

import jakarta.validation.constraints.NotBlank;

/**
 * A senha atual, pedida para começar o cadastro e para trocar os códigos de
 * recuperação.
 *
 * <p>O {@code @NotBlank} descreve o contrato; as rotas não usam {@code @Valid}
 * de propósito. Quem recusa a senha ausente é o {@code MfaService}, com a mesma
 * frase para corpo vazio, campo vazio e campo ausente: um app antigo não manda
 * corpo nenhum, e a pessoa precisa ler o que fazer em vez de "corpo malformado".
 */
public record MfaPasswordRequest(
        @NotBlank
        String password) {
}
