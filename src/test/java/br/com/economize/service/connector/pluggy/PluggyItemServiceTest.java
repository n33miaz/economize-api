package br.com.economize.service.connector.pluggy;

import br.com.economize.dto.connector.PluggyItemResponse;
import br.com.economize.exception.ResourceConflictException;
import br.com.economize.exception.ResourceNotFoundException;
import br.com.economize.model.PluggyItem;
import br.com.economize.model.User;
import br.com.economize.repository.ConnectorAccountRepository;
import br.com.economize.repository.PluggyItemRepository;
import br.com.economize.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PluggyItemServiceTest {

    private static final String EMAIL = "teste@economize.app";
    private static final String ITEM_ID = "0f8a8c0e-1111-2222-3333-444455556666";

    @Mock
    private PluggyClient pluggyClient;

    @Mock
    private UserRepository userRepository;

    @Mock
    private PluggyItemRepository pluggyItemRepository;

    @Mock
    private ConnectorAccountRepository accountRepository;

    private PluggyItemService service;

    private User user;

    @BeforeEach
    void setUp() {
        user = User.builder().id(UUID.randomUUID()).email(EMAIL).name("Teste").password("x").build();
        service = new PluggyItemService(pluggyClient, userRepository, pluggyItemRepository, accountRepository,
                new PluggyItemRevoker(pluggyClient));
        ReflectionTestUtils.setField(service, "itemIdsRaw", "");
        ReflectionTestUtils.setField(service, "ownerEmail", "");
    }

    @Test
    @DisplayName("connect-token: usa o UUID interno como clientUserId — e-mail (PII) nunca vai ao Pluggy")
    void connectTokenShouldStampInternalIdNotEmail() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyClient.authenticate()).thenReturn("api-key");
        when(pluggyClient.connectToken("api-key", user.getId().toString(), null)).thenReturn("widget-token");

        assertThat(service.connectToken(EMAIL, null)).isEqualTo("widget-token");

        verify(pluggyClient).connectToken("api-key", user.getId().toString(), null);
    }

    @Test
    @DisplayName("connect-token para atualização: itemId que não é do usuário responde 404, não 403")
    void connectTokenShouldHideForeignItems() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyItemRepository.findByItemIdAndUserId(ITEM_ID, user.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.connectToken(EMAIL, ITEM_ID))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(pluggyClient, never()).authenticate();
    }

    @Test
    @DisplayName("connect-token sem credenciais da aplicação responde 400 com instrução")
    void connectTokenShouldFailWithoutCredentials() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(false);

        assertThatThrownBy(() -> service.connectToken(EMAIL, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PLUGGY_CLIENT_ID");
    }

    @Test
    @DisplayName("registro: valida no Pluggy e grava com a instituição copiada do connector")
    void registerShouldValidateAtPluggyAndPersist() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyItemRepository.existsByItemId(ITEM_ID)).thenReturn(false);
        when(pluggyClient.authenticate()).thenReturn("api-key");
        when(pluggyClient.item("api-key", ITEM_ID)).thenReturn(Map.of(
                "id", ITEM_ID,
                "clientUserId", user.getId().toString(),
                "connector", Map.of("id", 201, "name", "Banco Inter")));
        when(pluggyItemRepository.saveAndFlush(any(PluggyItem.class))).thenAnswer(inv -> inv.getArgument(0));

        PluggyItemResponse response = service.register(EMAIL, "  " + ITEM_ID + " ");

        assertThat(response.itemId()).isEqualTo(ITEM_ID);
        assertThat(response.connectorId()).isEqualTo(201L);
        assertThat(response.connectorName()).isEqualTo("Banco Inter");

        ArgumentCaptor<PluggyItem> captor = ArgumentCaptor.forClass(PluggyItem.class);
        verify(pluggyItemRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getUser()).isSameAs(user);
    }

    @Test
    @DisplayName("registro apos reconexao do Connect limpa a marca pendente do mesmo item")
    void registerShouldClearNeedsUserActionForExistingOwnItem() {
        PluggyItem existente = PluggyItem.builder()
                .id(UUID.randomUUID()).user(user).itemId(ITEM_ID).connectorName("Banco Inter")
                .status("NEEDS_USER_ACTION").statusDetail("Reconecte").build();
        existente.setUpdateRequestedAt(java.time.OffsetDateTime.now().minusHours(1));
        existente.setProviderUpdatedAt(java.time.OffsetDateTime.now().minusDays(2));
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyItemRepository.findByItemIdAndUserId(ITEM_ID, user.getId())).thenReturn(Optional.of(existente));
        when(pluggyItemRepository.saveAndFlush(existente)).thenReturn(existente);

        PluggyItemResponse response = service.register(EMAIL, ITEM_ID);

        assertThat(response.status()).isEqualTo("UPDATED");
        assertThat(existente.getStatusDetail()).isNull();
        assertThat(existente.getProviderUpdatedAt()).isNull();
        assertThat(existente.getUpdateRequestedAt()).isNull();
        verify(pluggyItemRepository).saveAndFlush(existente);
        verify(pluggyClient, never()).authenticate();
    }

    @Test
    @DisplayName("registro de item SEM clientUserId é NEGADO (falha fechada), com o mesmo 404")
    void registerShouldRejectItemWithoutStamp() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyItemRepository.existsByItemId(ITEM_ID)).thenReturn(false);
        when(pluggyClient.authenticate()).thenReturn("api-key");
        // item criado fora do nosso widget (dashboard do Pluggy, outra
        // integração, id herdado da fase de itens globais): sem carimbo não há
        // dono comprovável, e aprovar entregaria o extrato de quem o criou a
        // qualquer conta que descubra o itemId
        when(pluggyClient.item("api-key", ITEM_ID)).thenReturn(Map.of(
                "id", ITEM_ID,
                "connector", Map.of("id", 201, "name", "Banco Inter")));

        assertThatThrownBy(() -> service.register(EMAIL, ITEM_ID))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(pluggyItemRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("registro: corrida de dois POST /items com o mesmo itemId vira 409, nunca 500")
    void registerShouldReturnConflictOnUniqueRace() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        // o duplo toque no onSuccess do widget passa pelos dois existsByItemId
        // antes de qualquer insert: quem perde a corrida bate no unique
        when(pluggyItemRepository.existsByItemId(ITEM_ID)).thenReturn(false);
        when(pluggyClient.authenticate()).thenReturn("api-key");
        when(pluggyClient.item("api-key", ITEM_ID)).thenReturn(Map.of(
                "id", ITEM_ID,
                "clientUserId", user.getId().toString(),
                "connector", Map.of("id", 201, "name", "Banco Inter")));
        when(pluggyItemRepository.saveAndFlush(any(PluggyItem.class)))
                .thenThrow(new DataIntegrityViolationException("uq_pluggy_items_item_id"));
        when(userRepository.existsById(user.getId())).thenReturn(true);

        assertThatThrownBy(() -> service.register(EMAIL, ITEM_ID))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("já está registrado");

        verify(pluggyClient, never()).deleteItem(any(), any());
    }

    @Test
    @DisplayName("registro de conta excluída não revoga o item que outra conta conseguiu gravar")
    void registerShouldKeepItemStoredForSomebodyElse() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        // livre na checagem prévia; gravado por outra conta quando o insert falha
        when(pluggyItemRepository.existsByItemId(ITEM_ID)).thenReturn(false, true);
        when(pluggyClient.authenticate()).thenReturn("api-key");
        when(pluggyClient.item("api-key", ITEM_ID)).thenReturn(Map.of(
                "id", ITEM_ID, "clientUserId", user.getId().toString()));
        when(pluggyItemRepository.saveAndFlush(any(PluggyItem.class)))
                .thenThrow(new DataIntegrityViolationException("uq_pluggy_items_item_id"));
        when(userRepository.existsById(user.getId())).thenReturn(false);

        assertThatThrownBy(() -> service.register(EMAIL, ITEM_ID))
                .isInstanceOf(ResponseStatusException.class);

        verify(pluggyClient, never()).deleteItem(any(), any());
    }

    @Test
    @DisplayName("registro de item inexistente no Pluggy responde 404 e não grava nada")
    void registerShouldRejectItemMissingAtPluggy() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyItemRepository.existsByItemId(ITEM_ID)).thenReturn(false);
        when(pluggyClient.authenticate()).thenReturn("api-key");
        when(pluggyClient.item("api-key", ITEM_ID)).thenReturn(null);

        assertThatThrownBy(() -> service.register(EMAIL, ITEM_ID))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(pluggyItemRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("registro de item carimbado para OUTRO usuário responde o mesmo 404 do inexistente")
    void registerShouldRejectItemStampedForAnotherUser() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyItemRepository.existsByItemId(ITEM_ID)).thenReturn(false);
        when(pluggyClient.authenticate()).thenReturn("api-key");
        when(pluggyClient.item("api-key", ITEM_ID)).thenReturn(Map.of(
                "id", ITEM_ID,
                "clientUserId", UUID.randomUUID().toString(),
                "connector", Map.of("id", 201, "name", "Banco Inter")));

        assertThatThrownBy(() -> service.register(EMAIL, ITEM_ID))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(pluggyItemRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("registro de itemId vinculado a outra conta responde 409 sem consultar o Pluggy")
    void registerShouldRejectDuplicatedItem() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyItemRepository.existsByItemId(ITEM_ID)).thenReturn(true);

        assertThatThrownBy(() -> service.register(EMAIL, ITEM_ID))
                .isInstanceOf(ResourceConflictException.class);

        verify(pluggyClient, never()).authenticate();
    }

    @Test
    @DisplayName("desvincular item de outro usuário responde 404 e não apaga nada")
    void unlinkShouldHideForeignItems() {
        UUID id = UUID.randomUUID();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyItemRepository.findByIdAndUserId(id, user.getId())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.unlink(EMAIL, id))
                .isInstanceOf(ResourceNotFoundException.class);

        verify(pluggyItemRepository, never()).delete(any());
        verify(pluggyClient, never()).authenticate();
    }

    @Test
    @DisplayName("desvincular remove o vínculo local e apaga o item no Pluggy")
    void unlinkShouldDeleteLocallyAndAtPluggy() {
        UUID id = UUID.randomUUID();
        PluggyItem item = PluggyItem.builder().id(id).user(user).itemId(ITEM_ID).build();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyItemRepository.findByIdAndUserId(id, user.getId())).thenReturn(Optional.of(item));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyClient.authenticate()).thenReturn("api-key");

        service.unlink(EMAIL, id);

        verify(pluggyItemRepository).delete(item);
        verify(pluggyClient).deleteItem("api-key", ITEM_ID);
    }

    @Test
    @DisplayName("falha do Pluggy na remoção remota não desfaz nem impede o desvínculo local")
    void unlinkShouldSurviveRemoteFailure() {
        UUID id = UUID.randomUUID();
        PluggyItem item = PluggyItem.builder().id(id).user(user).itemId(ITEM_ID).build();
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyItemRepository.findByIdAndUserId(id, user.getId())).thenReturn(Optional.of(item));
        when(pluggyClient.isConfigured()).thenReturn(true);
        when(pluggyClient.authenticate()).thenThrow(new IllegalStateException("Pluggy fora do ar"));

        service.unlink(EMAIL, id);

        verify(pluggyItemRepository).delete(item);
    }

    @Test
    @DisplayName("semente de env: migra só os itens ainda não registrados e pula o que sumiu do Pluggy")
    void seedFromEnvShouldMigrateOnlyPendingItems() {
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1, env-2, env-3");
        ReflectionTestUtils.setField(service, "ownerEmail", EMAIL);
        stubEnvOwner(EMAIL, List.of(user));
        when(pluggyItemRepository.existsByItemId("env-1")).thenReturn(true);
        when(pluggyItemRepository.existsByItemId("env-2")).thenReturn(false);
        when(pluggyItemRepository.existsByItemId("env-3")).thenReturn(false);
        when(pluggyClient.item("api-key", "env-2"))
                .thenReturn(Map.of("connector", Map.of("id", 612, "name", "Nubank")));
        // item que o dono apagou no dashboard: a semente não pode quebrar a sync
        when(pluggyClient.item("api-key", "env-3")).thenReturn(null);
        when(pluggyItemRepository.saveAndFlush(any(PluggyItem.class))).thenAnswer(inv -> inv.getArgument(0));

        service.seedFromEnv(user, "api-key");

        ArgumentCaptor<PluggyItem> captor = ArgumentCaptor.forClass(PluggyItem.class);
        verify(pluggyItemRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getItemId()).isEqualTo("env-2");
        assertThat(captor.getValue().getConnectorName()).isEqualTo("Nubank");
    }

    @Test
    @DisplayName("semente de env: duplicata de sync concorrente é ignorada e NÃO derruba a sincronização")
    void seedFromEnvShouldSurviveConcurrentDuplicate() {
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1, env-2");
        ReflectionTestUtils.setField(service, "ownerEmail", EMAIL);
        stubEnvOwner(EMAIL, List.of(user));
        when(pluggyItemRepository.existsByItemId("env-1")).thenReturn(false);
        when(pluggyItemRepository.existsByItemId("env-2")).thenReturn(false);
        when(pluggyClient.item("api-key", "env-1"))
                .thenReturn(Map.of("connector", Map.of("id", 612, "name", "Nubank")));
        when(pluggyClient.item("api-key", "env-2"))
                .thenReturn(Map.of("connector", Map.of("id", 201, "name", "Banco Inter")));
        // a outra sync do mesmo dono gravou env-1 entre o exists e o insert
        when(pluggyItemRepository.saveAndFlush(any(PluggyItem.class)))
                .thenThrow(new DataIntegrityViolationException("uq_pluggy_items_item_id"))
                .thenAnswer(inv -> inv.getArgument(0));
        when(userRepository.existsById(user.getId())).thenReturn(true);

        // não lança: a semente é idempotente e o segundo item continua entrando
        service.seedFromEnv(user, "api-key");

        verify(pluggyItemRepository, org.mockito.Mockito.times(2)).saveAndFlush(any(PluggyItem.class));
        verify(pluggyClient, never()).deleteItem(any(), any());
    }

    @Test
    @DisplayName("semente de env nunca roda para quem não é o dono declarado")
    void seedFromEnvShouldIgnoreOtherAccounts() {
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1");
        ReflectionTestUtils.setField(service, "ownerEmail", "dono@economize.app");

        service.seedFromEnv(user, "api-key");

        verify(pluggyItemRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("dono do env com item pendente é devolvido para a sincronização automática")
    void envOwnerWithPendingItemsIsReturned() {
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1, env-2");
        ReflectionTestUtils.setField(service, "ownerEmail", " " + EMAIL + " ");
        when(pluggyItemRepository.existsByItemId("env-1")).thenReturn(true);
        when(pluggyItemRepository.existsByItemId("env-2")).thenReturn(false);
        when(userRepository.findForSignIn(EMAIL)).thenReturn(Optional.of(user));

        assertThat(service.envOwnerWithPendingItems()).contains(user);
    }

    @Test
    @DisplayName("dono declarado com maiúsculas é a conta gravada em minúsculas")
    void envOwnerIsFoundWhateverTheCapitals() {
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1");
        ReflectionTestUtils.setField(service, "ownerEmail", EMAIL.toUpperCase(Locale.ROOT));
        when(userRepository.findForSignIn(any())).thenCallRealMethod();
        when(userRepository.findAllBySimilarEmail(EMAIL.toUpperCase(Locale.ROOT))).thenReturn(List.of(user));

        assertThat(service.envOwnerWithPendingItems()).contains(user);
    }

    @ParameterizedTest(name = "gravado \"{0}\", declarado \"{1}\"")
    @CsvSource(ignoreLeadingAndTrailingWhitespace = false, value = {
            "ana@example.com ,ana@example.com",
            " ana@example.com, ana@example.com ",
            "ANA@EXAMPLE.COM,ana@example.com",
            "ana@example.com,ANA@EXAMPLE.COM"
    })
    @DisplayName("dono gravado com espaços em volta ou em maiúsculas é escolhido, contado e semeado")
    void envOwnerIsSeededWhateverTheSpacesAndCapitals(String stored, String declared) {
        user.setEmail(stored);
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1");
        ReflectionTestUtils.setField(service, "ownerEmail", declared);
        when(userRepository.findForSignIn(any())).thenCallRealMethod();
        when(userRepository.findAllBySimilarEmail(declared.strip())).thenReturn(List.of(user));
        lenient().when(userRepository.findByEmail(stored)).thenReturn(Optional.of(user));
        when(pluggyClient.item("api-key", "env-1"))
                .thenReturn(Map.of("connector", Map.of("id", 612, "name", "Nubank")));
        when(pluggyItemRepository.saveAndFlush(any(PluggyItem.class))).thenAnswer(inv -> inv.getArgument(0));

        User chosen = service.envOwnerWithPendingItems().orElseThrow();
        service.seedFromEnv(chosen, "api-key");

        verify(pluggyItemRepository).saveAndFlush(any(PluggyItem.class));
        assertThat(service.pendingEnvItems(stored)).isEqualTo(1);
        assertThat(service.hasEnvSeed(stored)).isTrue();
    }

    @ParameterizedTest(name = "a conta exata vem primeiro na consulta: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("duas contas antigas de mesmo endereço: só a do endereço exato é a dona")
    void onlyTheExactAccountIsTheEnvOwner(boolean exactFirst) {
        User spaced = User.builder().id(UUID.randomUUID()).email(" " + EMAIL + " ").build();
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1");
        ReflectionTestUtils.setField(service, "ownerEmail", EMAIL);
        stubEnvOwner(EMAIL, exactFirst ? List.of(user, spaced) : List.of(spaced, user));
        lenient().when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        lenient().when(userRepository.findByEmail(spaced.getEmail())).thenReturn(Optional.of(spaced));
        lenient().when(pluggyClient.item("api-key", "env-1"))
                .thenReturn(Map.of("connector", Map.of("id", 612, "name", "Nubank")));
        lenient().when(pluggyItemRepository.saveAndFlush(any(PluggyItem.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        service.seedFromEnv(spaced, "api-key");

        verify(pluggyItemRepository, never()).saveAndFlush(any());
        assertThat(service.pendingEnvItems(spaced.getEmail())).isZero();
        assertThat(service.hasEnvSeed(spaced.getEmail())).isFalse();
        assertThat(service.envOwnerWithPendingItems()).contains(user);

        service.seedFromEnv(user, "api-key");

        ArgumentCaptor<PluggyItem> seeded = ArgumentCaptor.forClass(PluggyItem.class);
        verify(pluggyItemRepository).saveAndFlush(seeded.capture());
        assertThat(seeded.getValue().getUser()).isSameAs(user);
        assertThat(service.pendingEnvItems(EMAIL)).isEqualTo(1);
    }

    @ParameterizedTest(name = "contas parecidas: {0}")
    @ValueSource(ints = {0, 2})
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("dono sem conta, ou com duas possíveis: ninguém é semeado e o log avisa sem o endereço")
    void unclearEnvOwnerSeedsNobody(int candidates, CapturedOutput output) {
        user.setEmail(" " + EMAIL);
        User other = User.builder().id(UUID.randomUUID()).email(EMAIL + " ").build();
        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1, env-2");
        ReflectionTestUtils.setField(service, "ownerEmail", EMAIL);
        stubEnvOwner(EMAIL, List.of(user, other).subList(0, candidates));

        service.seedFromEnv(user, "api-key");

        assertThat(output.getAll().lines().filter(line -> line.contains("PLUGGY_OWNER_EMAIL"))).hasSize(1);
        assertThat(output.getAll()).doesNotContain(EMAIL);
        assertThat(service.envOwnerWithPendingItems()).isEmpty();
        verify(pluggyItemRepository, never()).saveAndFlush(any());
        verifyNoInteractions(pluggyClient);
    }

    @Test
    @DisplayName("sem item pendente, ou sem dono declarado, ninguém é acrescentado")
    void envOwnerWithoutPendingItemsIsNotReturned() {
        assertThat(service.envOwnerWithPendingItems()).isEmpty();

        ReflectionTestUtils.setField(service, "itemIdsRaw", "env-1");
        ReflectionTestUtils.setField(service, "ownerEmail", EMAIL);
        when(pluggyItemRepository.existsByItemId("env-1")).thenReturn(true);

        assertThat(service.envOwnerWithPendingItems()).isEmpty();
        verifyNoInteractions(userRepository);
    }

    @Test
    @DisplayName("listagem devolve as conexões do usuário sem nenhum segredo")
    void listShouldReturnUserItems() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(pluggyItemRepository.findAllByUserIdOrderByCreatedAtAsc(user.getId()))
                .thenReturn(List.of(PluggyItem.builder()
                        .id(UUID.randomUUID()).user(user).itemId(ITEM_ID)
                        .connectorId(201L).connectorName("Banco Inter").build()));

        List<PluggyItemResponse> items = service.list(EMAIL);

        assertThat(items).hasSize(1);
        assertThat(items.get(0).connectorName()).isEqualTo("Banco Inter");
        assertThat(items.get(0).itemId()).isEqualTo(ITEM_ID);
    }

    /** A consulta devolve estas contas; quem escolhe entre elas é o findForSignIn de verdade. */
    private void stubEnvOwner(String declared, List<User> similar) {
        lenient().when(userRepository.findForSignIn(declared)).thenCallRealMethod();
        lenient().when(userRepository.findAllBySimilarEmail(declared)).thenReturn(similar);
    }
}
