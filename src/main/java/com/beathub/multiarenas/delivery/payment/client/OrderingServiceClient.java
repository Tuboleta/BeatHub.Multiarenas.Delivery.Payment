package com.beathub.multiarenas.delivery.payment.client;

import com.beathub.multiarenas.delivery.payment.client.dto.PedidoClientResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

@Component
@RequiredArgsConstructor
@Slf4j
public class OrderingServiceClient {

    private final RestClient.Builder restClientBuilder;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final com.beathub.multiarenas.delivery.payment.security.JwtTokenProvider jwtTokenProvider;

    @Value("${services.ordering.url:http://localhost:8082/api/v1/ordering}")
    private String orderingServiceUrl;

    private String resolveAuthToken(String authToken) {
        if (authToken != null && !authToken.isBlank()) {
            return authToken.startsWith("Bearer ") ? authToken : "Bearer " + authToken;
        }
        return "Bearer " + jwtTokenProvider.generarInternalServiceToken(null);
    }

    public void updateOrderStatus(Long pedidoId, Integer nuevoEstadoId, String observacion, String authToken) {
        updateOrderStatus(pedidoId, nuevoEstadoId, observacion, authToken, null, null, null, null);
    }

    public void updateOrderStatus(Long pedidoId, Integer nuevoEstadoId, String observacion, String authToken,
            String autorizacion, String terminal, BigDecimal monto) {
        updateOrderStatus(pedidoId, nuevoEstadoId, observacion, authToken, autorizacion, terminal, monto, null);
    }

    public void updateOrderStatus(Long pedidoId, Integer nuevoEstadoId, String observacion, String authToken,
            String autorizacion, String terminal, BigDecimal monto, String tipoPago) {
        String effectiveToken = resolveAuthToken(authToken);

        // Mapeo defensivo de estados de Flujo 5 (Payment) a Flujo 4 (Ordering):
        // Payment 23 / 2 (Aprobado) -> Ordering 13 (PAGADO)
        // Payment 25 / 4 (Reversado) -> Ordering 20 (CANCELADO)
        // Payment 24 / 26 / 3 / 5 (Rechazado/Anulado) -> Ordering 21 (RECHAZADO)
        Integer orderingEstadoId = nuevoEstadoId;
        if (Integer.valueOf(23).equals(nuevoEstadoId) || Integer.valueOf(2).equals(nuevoEstadoId)) {
            orderingEstadoId = 13;
        } else if (Integer.valueOf(25).equals(nuevoEstadoId) || Integer.valueOf(4).equals(nuevoEstadoId)) {
            orderingEstadoId = 20;
        } else if (Integer.valueOf(24).equals(nuevoEstadoId) || Integer.valueOf(26).equals(nuevoEstadoId)
                || Integer.valueOf(3).equals(nuevoEstadoId) || Integer.valueOf(5).equals(nuevoEstadoId)) {
            orderingEstadoId = 21;
        }

        // Si el estado es Pagado (13), intentar confirmar formalmente el pago en
        // Ordering (TCPOS + Entrega)
        if (Integer.valueOf(13).equals(orderingEstadoId)) {
            try {
                String confirmUrl = orderingServiceUrl + "/pedidos/" + pedidoId + "/confirmar-pago";
                Map<String, Object> confirmBody = new HashMap<>();

                String resolvedTipoPago = (tipoPago != null && !tipoPago.isBlank())
                        ? tipoPago
                        : ("MERCADOPAGO".equalsIgnoreCase(terminal) ? "Tarjeta de crédito o débito"
                                : "Tarjeta de crédito o débito");
                confirmBody.put("tipoPago", resolvedTipoPago);
                confirmBody.put("autorizacion",
                        (autorizacion != null && !autorizacion.isBlank()) ? autorizacion : "APROBADO");
                confirmBody.put("terminal", (terminal != null && !terminal.isBlank()) ? terminal : "PWA_GATEWAY");
                if (monto != null && monto.compareTo(BigDecimal.ZERO) > 0) {
                    confirmBody.put("monto", monto);
                }

                RestClient.RequestHeadersSpec<?> confirmReq = restClientBuilder.build()
                        .post()
                        .uri(confirmUrl)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", effectiveToken)
                        .body(confirmBody);

                confirmReq.retrieve().toBodilessEntity();
                log.info("Pago confirmado exitosamente en Ordering para pedido {} vía /confirmar-pago con medio: {}",
                        pedidoId, resolvedTipoPago);
                return;
            } catch (Exception ex) {
                log.warn("No se pudo invocar /confirmar-pago para pedido {}: {}. Aplicando fallback a /estado",
                        pedidoId, ex.getMessage());
            }
        }

        String url = orderingServiceUrl + "/pedidos/" + pedidoId + "/estado";

        Map<String, Object> body = Map.of(
                "nuevoEstadoId", orderingEstadoId,
                "estadoId", orderingEstadoId,
                "observacion",
                observacion != null ? observacion : "Estado actualizado por pasarela de pagos Credibanco");

        try {
            RestClient.RequestHeadersSpec<?> req = restClientBuilder.build()
                    .patch()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", effectiveToken)
                    .body(body);

            req.retrieve().toBodilessEntity();
            log.info("Notificado cambio de estado para pedido {} a estado {}", pedidoId, orderingEstadoId);
        } catch (Exception ex) {
            log.error("Error al notificar al microservicio Ordering para pedido {}: {}", pedidoId, ex.getMessage());
        }
    }

    public Optional<PedidoClientResponse> getPedido(Long pedidoId, String authToken) {
        String url = orderingServiceUrl + "/pedidos/" + pedidoId;

        try {
            RestClient.RequestHeadersSpec<?> req = restClientBuilder.build()
                    .get()
                    .uri(url)
                    .accept(MediaType.APPLICATION_JSON);

            req.header("Authorization", resolveAuthToken(authToken));

            String responseBody = req.retrieve().body(String.class);
            if (responseBody != null) {
                JsonNode root = objectMapper.readTree(responseBody);
                JsonNode dataNode = root.has("data") ? root.get("data") : root;
                PedidoClientResponse pedido = objectMapper.treeToValue(dataNode, PedidoClientResponse.class);
                return Optional.ofNullable(pedido);
            }
        } catch (Exception ex) {
            log.error("Error al consultar pedido {} en Ordering Service: {}", pedidoId, ex.getMessage());
        }
        return Optional.empty();
    }

    public void asociarGrupoPago(Long pedidoId, Long grupoPagoId, String authToken) {
        String url = orderingServiceUrl + "/pedidos/" + pedidoId + "/grupo-pago?grupoPagoId=" + grupoPagoId;

        try {
            RestClient.RequestHeadersSpec<?> req = restClientBuilder.build()
                    .patch()
                    .uri(url)
                    .accept(MediaType.APPLICATION_JSON)
                    .header("Authorization", resolveAuthToken(authToken));

            req.retrieve().toBodilessEntity();
            log.info("Asociado grupoPagoId {} al pedido {} en Ordering", grupoPagoId, pedidoId);
        } catch (Exception ex) {
            log.error("Error al asociar grupoPagoId {} al pedido {} en Ordering: {}", grupoPagoId, pedidoId,
                    ex.getMessage());
        }
    }

    public void syncDaviviendaDiscount(Long pedidoId, boolean esDavivienda, String authToken) {
        if (pedidoId == null) {
            return;
        }
        String url = orderingServiceUrl + "/pedidos/" + pedidoId + "/descuento-davivienda?esDavivienda="
                + esDavivienda;

        try {
            RestClient.RequestHeadersSpec<?> req = restClientBuilder.build()
                    .patch()
                    .uri(url)
                    .accept(MediaType.APPLICATION_JSON)
                    .header("Authorization", resolveAuthToken(authToken));

            req.retrieve().toBodilessEntity();
            log.info("Sincronizado descuento Davivienda (esDavivienda={}) en Ordering para pedido {}", esDavivienda,
                    pedidoId);
        } catch (Exception ex) {
            log.warn("No se pudo sincronizar descuento Davivienda (esDavivienda={}) en Ordering para pedido {}: {}",
                    esDavivienda, pedidoId, ex.getMessage());
        }
    }
}
