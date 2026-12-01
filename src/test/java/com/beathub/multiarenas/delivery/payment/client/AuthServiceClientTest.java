package com.beathub.multiarenas.delivery.payment.client;

import com.beathub.multiarenas.delivery.payment.client.dto.UserClientResponse;
import com.beathub.multiarenas.delivery.payment.config.RestClientConfig;
import com.beathub.multiarenas.delivery.payment.security.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AuthServiceClientTest {

    @Test
    @DisplayName("getUsuario deserializa correctamente UserProfileResponse con creacionFecha LocalDateTime y direccion")
    void getUsuario_DeserializaCreacionFechaYDireccionConObjectMapperDeConfig() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        ObjectMapper objectMapper = new RestClientConfig().objectMapper();
        JwtTokenProvider jwtTokenProvider = mock(JwtTokenProvider.class);
        when(jwtTokenProvider.generarInternalServiceToken(any())).thenReturn("internal-jwt-token");

        AuthServiceClient client = new AuthServiceClient(builder, objectMapper, jwtTokenProvider);
        ReflectionTestUtils.setField(client, "authServiceUrl", "http://auth.local/api/v1/auth");

        String authResponseJson = """
                {
                  "success": true,
                  "message": "Usuario encontrado",
                  "data": {
                    "usuarioId": 42,
                    "username": "cliente42",
                    "ssoId": "sso-42",
                    "ssoProvider": "TUBOLETA",
                    "nombres": "Ana",
                    "apellidos": "Gomez",
                    "tipoDocumentoId": 1,
                    "numeroDocumento": "1020304050",
                    "email": "ana@example.com",
                    "telefono": "3001112233",
                    "direccion": "Calle 93 # 15-27",
                    "creacionFecha": "2026-11-18T14:22:10.123456"
                  }
                }
                """;

        server.expect(requestTo("http://auth.local/api/v1/auth/usuarios/42"))
                .andRespond(withSuccess(authResponseJson, MediaType.APPLICATION_JSON));

        Optional<UserClientResponse> result = client.getUsuario(42L);

        assertTrue(result.isPresent());
        UserClientResponse user = result.get();
        assertEquals(42L, user.getUsuarioId());
        assertEquals("Calle 93 # 15-27", user.getDireccion());
        assertEquals("1020304050", user.getNumeroDocumento());
        assertEquals(LocalDateTime.of(2026, 11, 18, 14, 22, 10, 123456000), user.getCreacionFecha());
        server.verify();
    }

    @Test
    @DisplayName("getUsuario no cachea indefinidamente un perfil sin direccion y consulta de nuevo en siguiente intento")
    void getUsuario_NoCacheaPerfilSinDireccion() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        ObjectMapper objectMapper = new RestClientConfig().objectMapper();
        JwtTokenProvider jwtTokenProvider = mock(JwtTokenProvider.class);
        when(jwtTokenProvider.generarInternalServiceToken(any())).thenReturn("internal-jwt-token");

        AuthServiceClient client = new AuthServiceClient(builder, objectMapper, jwtTokenProvider);
        ReflectionTestUtils.setField(client, "authServiceUrl", "http://auth.local/api/v1/auth");

        String withoutAddressJson = """
                {
                  "success": true,
                  "data": {
                    "usuarioId": 77,
                    "email": "sin.dir@example.com",
                    "direccion": null,
                    "creacionFecha": "2026-11-20T10:00:00"
                  }
                }
                """;
        String withAddressJson = """
                {
                  "success": true,
                  "data": {
                    "usuarioId": 77,
                    "email": "sin.dir@example.com",
                    "direccion": "Carrera 7 # 71-21",
                    "creacionFecha": "2026-11-20T10:00:00"
                  }
                }
                """;

        server.expect(requestTo("http://auth.local/api/v1/auth/usuarios/77"))
                .andRespond(withSuccess(withoutAddressJson, MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://auth.local/api/v1/auth/usuarios/77"))
                .andRespond(withSuccess(withAddressJson, MediaType.APPLICATION_JSON));

        Optional<UserClientResponse> first = client.getUsuario(77L);
        Optional<UserClientResponse> second = client.getUsuario(77L);

        assertTrue(first.isPresent());
        assertNull(first.get().getDireccion());
        assertTrue(second.isPresent());
        assertEquals("Carrera 7 # 71-21", second.get().getDireccion());
        server.verify();
    }
}
