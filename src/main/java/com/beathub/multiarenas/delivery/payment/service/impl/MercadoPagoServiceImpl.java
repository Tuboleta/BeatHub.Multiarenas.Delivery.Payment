package com.beathub.multiarenas.delivery.payment.service.impl;

import com.beathub.multiarenas.delivery.payment.client.AuthServiceClient;
import com.beathub.multiarenas.delivery.payment.client.MercadoPagoRestClient;
import com.beathub.multiarenas.delivery.payment.client.NotificationServiceClient;
import com.beathub.multiarenas.delivery.payment.client.OrderingServiceClient;
import com.beathub.multiarenas.delivery.payment.client.dto.UserClientResponse;
import com.beathub.multiarenas.delivery.payment.client.dto.PedidoClientResponse;
import com.beathub.multiarenas.delivery.payment.client.dto.mercadopago.*;
import com.beathub.multiarenas.delivery.payment.config.MercadoPagoAccount;
import com.beathub.multiarenas.delivery.payment.config.MercadoPagoProperties;
import com.beathub.multiarenas.delivery.payment.dto.request.*;
import com.beathub.multiarenas.delivery.payment.dto.response.*;
import com.beathub.multiarenas.delivery.payment.entity.*;
import com.beathub.multiarenas.delivery.payment.exception.PaymentException;
import com.beathub.multiarenas.delivery.payment.exception.ResourceNotFoundException;
import com.beathub.multiarenas.delivery.payment.exception.UnauthorizedException;
import com.beathub.multiarenas.delivery.payment.repository.*;
import com.beathub.multiarenas.delivery.payment.service.HmacSignatureService;
import com.beathub.multiarenas.delivery.payment.service.MercadoPagoService;
import com.beathub.multiarenas.delivery.payment.service.IntegrationAuditService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;

@Service
@RequiredArgsConstructor
@Slf4j
public class MercadoPagoServiceImpl implements MercadoPagoService {

    private final PedidoPagoRepository pedidoPagoRepository;
    private final TipoPagoRepository tipoPagoRepository;
    private final MedioPagoRepository medioPagoRepository;
    private final GrupoPagoUsuarioRepository grupoPagoUsuarioRepository;
    private final GrupoPagoRepository grupoPagoRepository;
    private final com.beathub.multiarenas.delivery.payment.repository.GrupoPagoPedidoRepository grupoPagoPedidoRepository;
    private final ClientePagoRepository clientePagoRepository;
    private final TarjetaClientePagoRepository tarjetaClientePagoRepository;
    private final MercadoPagoRestClient mercadoPagoClient;
    private final OrderingServiceClient orderingClient;
    private final NotificationServiceClient notificationServiceClient;
    private final AuthServiceClient authServiceClient;
    private final MercadoPagoProperties mercadoPagoProperties;
    private final HmacSignatureService hmacSignatureService;
    private final ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager entityManager;

    private static final int PASARELA_MERCADOPAGO_ID = IntegrationAuditService.SERVICIO_MERCADOPAGO;

    /**
     * Ventana mínima entre consultas síncronas a la API de Mercado Pago para un
     * mismo pago.
     * Protege el Gateway y los límites de tasa (rate limits) de Mercado Pago bajo
     * tráfico masivo,
     * permitiendo que el Webhook actualice la BD en tiempo real sin tormentas de
     * polling.
     */
    private static final long EXTERNAL_SYNC_COOLDOWN_MS = 15_000L;
    private static final int MAX_SYNC_CACHE_ENTRIES = 5_000;
    private final java.util.concurrent.ConcurrentHashMap<Long, Long> lastExternalSyncByPagoId = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    @Transactional
    public PaymentInitResponse initiateOrder(InitPaymentRequest request, String arenaId, Long usuarioId) {
        MercadoPagoAccount mpAccount = (request.isDaviviendaPromo()
                || "davivienda".equalsIgnoreCase(request.getCuenta()))
                        ? MercadoPagoAccount.DAVIVIENDA_10
                        : MercadoPagoAccount.STANDARD;

        if (mpAccount.isDavivienda()) {
            if (!mercadoPagoProperties.getDavivienda().isConfigured()) {
                throw new PaymentException(
                        "La subcuenta de Mercado Pago para clientes Davivienda no se encuentra configurada en el servidor.");
            }
        }

        String referenciaPago = "MP-ORD-" + System.currentTimeMillis() + "-"
                + UUID.randomUUID().toString().substring(0, 6).toUpperCase();

        TipoPago tipoPago = tipoPagoRepository.findById(request.getTipoPagoId())
                .orElseGet(() -> tipoPagoRepository.findById(1).orElse(null));

        MedioPago medioPago = request.getMedioPagoId() != null
                ? medioPagoRepository.findById(request.getMedioPagoId()).orElse(null)
                : null;

        GrupoPagoUsuario grupoPagoUsuario = request.getGrupoPagoUsuarioId() != null
                ? grupoPagoUsuarioRepository.findById(request.getGrupoPagoUsuarioId()).orElse(null)
                : null;

        // BU-03: Validación estricta y sincronización del monto contra Ordering
        // (Fail-Closed)
        PedidoClientResponse pedidoInfo = null;
        if (request.getPedidoId() != null) {
            try {
                pedidoInfo = orderingClient.getPedido(request.getPedidoId(), null)
                        .orElseThrow(() -> new PaymentException(
                                "Pedido #" + request.getPedidoId() + " no encontrado en el servicio de órdenes."));
            } catch (PaymentException pe) {
                throw pe;
            } catch (Exception ex) {
                log.error("[BU-03] Error consultando Ordering para pedido #{}: {}", request.getPedidoId(),
                        ex.getMessage());
                throw new PaymentException("El servicio de órdenes no está disponible. No se puede iniciar el pago.");
            }

            if (pedidoInfo.getValorTotal() == null || pedidoInfo.getValorTotal().compareTo(BigDecimal.ZERO) <= 0) {
                throw new PaymentException("El pedido no tiene un monto válido para pago.");
            }

            if (request.getGrupoPagoUsuarioId() == null) {
                if (pedidoInfo.getUsuarioId() != null && !pedidoInfo.getUsuarioId().equals(usuarioId)) {
                    throw new PaymentException("El pedido no pertenece al usuario autenticado");
                }
                BigDecimal valorTotalOficial = calcularValorTotalOficial(pedidoInfo, request.getPedidoIds());
                BigDecimal descuentoPrevioOrdering = calcularDescuentoTotalOrdering(pedidoInfo, request.getPedidoIds());
                if (!mpAccount.isDavivienda() && descuentoPrevioOrdering.compareTo(BigDecimal.ZERO) > 0) {
                    // El pedido tenía descuento Davivienda de un intento previo, pero ahora paga
                    // por cuenta STANDARD
                    BigDecimal valorBrutoRestaurado = valorTotalOficial.add(descuentoPrevioOrdering)
                            .setScale(2, RoundingMode.HALF_UP);
                    log.info(
                            "[MercadoPago STANDARD] Pedido #{} tenía descuento Davivienda previo ({}) en Ordering. Restaurando valor bruto sin descuento: {} -> {}",
                            request.getPedidoId(), descuentoPrevioOrdering, valorTotalOficial, valorBrutoRestaurado);
                    valorTotalOficial = valorBrutoRestaurado;
                    orderingClient.syncDaviviendaDiscount(request.getPedidoId(), false, null);
                }
                if (request.getMonto() != null && request.getMonto().compareTo(valorTotalOficial) != 0) {
                    log.warn("[BU-03] Monto manipulado por el cliente en MP ({}). Reemplazado por oficial: {}",
                            request.getMonto(), valorTotalOficial);
                }
                request.setMonto(valorTotalOficial);
            } else {
                if (grupoPagoUsuario == null) {
                    throw new PaymentException("La cuota de pago grupal especificada no existe.");
                }
                GrupoPago gp = grupoPagoUsuario.getGrupoPago();
                if (gp != null && gp.getPedidoId() != null
                        && !request.getPedidoId().equals(gp.getPedidoId())) {
                    boolean pedidoAsociado = grupoPagoPedidoRepository.existsByGrupoPagoIdAndPedidoId(gp.getId(),
                            request.getPedidoId());
                    if (!pedidoAsociado) {
                        throw new PaymentException("La cuota de pago grupal no corresponde al pedido indicado.");
                    }
                }
                if (grupoPagoUsuario.getUsuarioId() != null
                        && !grupoPagoUsuario.getUsuarioId().equals(0L)
                        && !grupoPagoUsuario.getUsuarioId().equals(usuarioId)) {
                    throw new PaymentException("La cuota de pago grupal no pertenece al usuario autenticado");
                }

                boolean esLibre = gp != null && "LIBRE_PAGO".equalsIgnoreCase(gp.getModalidadDivision());

                if (esLibre || grupoPagoUsuario.getMontoAsignado() == null) {
                    // Modalidad LIBRE APORTE: Respetar el monto que el usuario ingresó
                    if (request.getMonto() == null || request.getMonto().compareTo(BigDecimal.ZERO) <= 0) {
                        throw new PaymentException("Debe ingresar un monto válido a aportar.");
                    }
                    if (gp != null && gp.getSaldoPendiente() != null
                            && request.getMonto().compareTo(gp.getSaldoPendiente()) > 0) {
                        throw new PaymentException("El monto a aportar ($" + request.getMonto()
                                + ") supera el saldo pendiente del grupo ($" + gp.getSaldoPendiente() + ").");
                    }
                    // request.getMonto() se mantiene intacto sin ser alterado
                } else {
                    // Modalidad POR PARTES IGUALES: Cuota fija preasignada
                    BigDecimal asignado = grupoPagoUsuario.getMontoAsignado();
                    BigDecimal pagado = grupoPagoUsuario.getMontoPagado() != null
                            ? grupoPagoUsuario.getMontoPagado()
                            : BigDecimal.ZERO;
                    BigDecimal saldoCuota = asignado.subtract(pagado);
                    if (saldoCuota.compareTo(BigDecimal.ZERO) <= 0) {
                        if (gp != null && gp.getSaldoPendiente() != null
                                && gp.getSaldoPendiente().compareTo(BigDecimal.ZERO) > 0) {
                            saldoCuota = gp.getSaldoPendiente();
                        } else {
                            throw new PaymentException("La cuota de pago grupal ya se encuentra saldada.");
                        }
                    }
                    if (gp != null && gp.getSaldoPendiente() != null
                            && saldoCuota.compareTo(gp.getSaldoPendiente()) > 0) {
                        saldoCuota = gp.getSaldoPendiente();
                    }
                    request.setMonto(saldoCuota);
                }
            }
        }

        if (mpAccount.isDavivienda()) {
            BigDecimal subtotalProductos = (pedidoInfo != null)
                    ? calcularSubtotalProductos(pedidoInfo, request.getPedidoIds())
                    : request.getMonto();

            BigDecimal discountPct = mercadoPagoProperties.getDaviviendaDiscountPercentage();
            BigDecimal discountFactor = discountPct.divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP);
            BigDecimal discountAmount = subtotalProductos.multiply(discountFactor).setScale(2, RoundingMode.HALF_UP);

            BigDecimal descuentoEnOrdering = (pedidoInfo != null)
                    ? calcularDescuentoTotalOrdering(pedidoInfo, request.getPedidoIds())
                    : BigDecimal.ZERO;

            BigDecimal chargeAmount;
            if (descuentoEnOrdering.compareTo(BigDecimal.ZERO) > 0) {
                // Ordering ya aplicó el descuento Davivienda al valorTotal del pedido
                chargeAmount = request.getMonto();
            } else {
                // El pedido viene con valor bruto; aplicar el descuento promocional y
                // sincronizar en Ordering
                chargeAmount = request.getMonto().subtract(discountAmount).setScale(2, RoundingMode.HALF_UP);
                if (request.getPedidoId() != null && request.getGrupoPagoUsuarioId() == null) {
                    orderingClient.syncDaviviendaDiscount(request.getPedidoId(), true, null);
                }
            }

            log.info(
                    "[MercadoPago Davivienda {}%] Pedido #{}: Monto base={}, Subtotal productos={}, Descuento (solo productos)={}, Descuento en Ordering={}, Total a cobrar={}",
                    discountPct, request.getPedidoId(), request.getMonto(), subtotalProductos, discountAmount,
                    descuentoEnOrdering, chargeAmount);
            request.setMonto(chargeAmount);
        }

        Map<String, Object> extraParams = request.getExtraParams() != null ? new HashMap<>(request.getExtraParams())
                : new HashMap<>();
        String jsonParamsStr = null;
        try {
            jsonParamsStr = objectMapper.writeValueAsString(extraParams);
        } catch (Exception ignored) {
        }

        // 1. Guardar PedidoPago inicial
        Long effectiveUsuarioId = (usuarioId != null && usuarioId > 0) ? usuarioId : 0L;
        PedidoPago pedidoPago = PedidoPago.builder()
                .pedidoId(request.getPedidoId())
                .grupoPedidoId(request.getGrupoPedidoId())
                .arenaId(arenaId)
                .usuarioId(effectiveUsuarioId)
                .tipoPago(tipoPago)
                .medioPago(medioPago)
                .grupoPagoUsuario(grupoPagoUsuario)
                .pasarelaId(PASARELA_MERCADOPAGO_ID)
                .monto(request.getMonto())
                .mpAccount(mpAccount.name())
                .moneda(mercadoPagoProperties.getCurrency())
                .referenciaPago(referenciaPago)
                .jsonParams(jsonParamsStr)
                .estadoId(PedidoPago.ESTADO_INICIADO) // 22: Iniciado (Flujo 5)
                .creacionUsuario(effectiveUsuarioId)
                .build();

        pedidoPago = pedidoPagoRepository.save(pedidoPago);

        // 2. URLs de redirecci�n (Callbacks provistos por el Front o configuraci�n)
        String returnUrl = null;
        if (request.getCallbackUrl() != null && !request.getCallbackUrl().isBlank()) {
            returnUrl = request.getCallbackUrl().trim();
        } else if (request.getReturnUrl() != null && !request.getReturnUrl().isBlank()) {
            returnUrl = request.getReturnUrl().trim();
        } else if (mercadoPagoProperties.getDefaultReturnUrl() != null
                && !mercadoPagoProperties.getDefaultReturnUrl().isBlank()) {
            returnUrl = mercadoPagoProperties.getDefaultReturnUrl();
        } else {
            returnUrl = "http://localhost:3000/checkout/payment-return";
        }

        String failUrl = null;
        if (request.getCallbackUrl() != null && !request.getCallbackUrl().isBlank()) {
            failUrl = request.getCallbackUrl().trim();
        } else if (request.getFailUrl() != null && !request.getFailUrl().isBlank()) {
            failUrl = request.getFailUrl().trim();
        } else if (mercadoPagoProperties.getDefaultFailUrl() != null
                && !mercadoPagoProperties.getDefaultFailUrl().isBlank()) {
            failUrl = mercadoPagoProperties.getDefaultFailUrl();
        } else {
            failUrl = returnUrl;
        }

        // 3. Resolver datos del cliente real (Payer)
        String payerEmail = null;
        String payerFirstName = null;
        String payerLastName = null;
        String payerPhone = null;
        String payerPhoneAreaCode = "57";
        String payerDocType = "CC";
        String payerDocNumber = null;
        MpOrderRequest.Address payerAddress = null;

        // A. Prioridad 1: Objeto 'payer' expl�cito del request (est�ndar .NET)
        if (request.getPayer() != null) {
            var p = request.getPayer();
            if (p.getEmail() != null && !p.getEmail().isBlank())
                payerEmail = p.getEmail().trim();
            if (p.getFirstName() != null && !p.getFirstName().isBlank())
                payerFirstName = p.getFirstName().trim();
            if (p.getLastName() != null && !p.getLastName().isBlank())
                payerLastName = p.getLastName().trim();
            if (p.getSurname() != null && !p.getSurname().isBlank() && payerLastName == null)
                payerLastName = p.getSurname().trim();
            if (p.getName() != null && !p.getName().isBlank()) {
                String fullName = p.getName().trim();
                if (payerFirstName == null && payerLastName == null) {
                    String[] parts = fullName.split("\\s+", 2);
                    payerFirstName = parts[0];
                    if (parts.length > 1) {
                        payerLastName = parts[1];
                    }
                } else if (payerFirstName == null) {
                    payerFirstName = fullName;
                }
            }
            if (p.getPhone() != null && !p.getPhone().isBlank())
                payerPhone = p.getPhone().trim();
            if (p.getPhoneAreaCode() != null && !p.getPhoneAreaCode().isBlank())
                payerPhoneAreaCode = p.getPhoneAreaCode().trim();
            if (p.getIdentificationType() != null && !p.getIdentificationType().isBlank())
                payerDocType = p.getIdentificationType().trim();
            if (p.getIdentificationNumber() != null && !p.getIdentificationNumber().isBlank())
                payerDocNumber = p.getIdentificationNumber().trim();
            if (p.getAddress() != null) {
                payerAddress = mergeAddressFromDto(payerAddress, p.getAddress());
            }
        }

        // B. Prioridad 2: extraParams del request
        if (request.getExtraParams() != null) {
            var ep = request.getExtraParams();
            if (payerEmail == null && ep.get("email") != null)
                payerEmail = String.valueOf(ep.get("email")).trim();
            if (payerEmail == null && ep.get("emailCliente") != null)
                payerEmail = String.valueOf(ep.get("emailCliente")).trim();
            if (payerFirstName == null && ep.get("nombre") != null)
                payerFirstName = String.valueOf(ep.get("nombre")).trim();
            if (payerFirstName == null && ep.get("nombreCliente") != null)
                payerFirstName = String.valueOf(ep.get("nombreCliente")).trim();
            if (payerLastName == null && ep.get("apellido") != null)
                payerLastName = String.valueOf(ep.get("apellido")).trim();
            if (payerLastName == null && ep.get("apellidoCliente") != null)
                payerLastName = String.valueOf(ep.get("apellidoCliente")).trim();
            if (payerPhone == null && ep.get("telefono") != null)
                payerPhone = String.valueOf(ep.get("telefono")).trim();
            if (payerDocNumber == null && ep.get("documento") != null)
                payerDocNumber = String.valueOf(ep.get("documento")).trim();
            if (payerDocType == null && ep.get("tipoDocumento") != null)
                payerDocType = String.valueOf(ep.get("tipoDocumento")).trim();

            payerAddress = mergeAddressFromExtraParams(payerAddress, ep);
        }

        // C. Prioridad 3: Datos de cliente registrados en el Pedido (Ordering)
        if (pedidoInfo != null) {
            if (payerEmail == null && pedidoInfo.getClienteEmail() != null && !pedidoInfo.getClienteEmail().isBlank()) {
                payerEmail = pedidoInfo.getClienteEmail().trim();
            }
            if (payerFirstName == null && pedidoInfo.getClienteNombre() != null
                    && !pedidoInfo.getClienteNombre().isBlank()) {
                String[] parts = pedidoInfo.getClienteNombre().trim().split("\\s+", 2);
                payerFirstName = parts[0];
                if (payerLastName == null && parts.length > 1) {
                    payerLastName = parts[1];
                }
            }
            if (payerPhone == null && pedidoInfo.getClienteTelefono() != null
                    && !pedidoInfo.getClienteTelefono().isBlank()) {
                payerPhone = pedidoInfo.getClienteTelefono().trim();
            }
            if (payerDocNumber == null && pedidoInfo.getClienteDocumento() != null
                    && !pedidoInfo.getClienteDocumento().isBlank()) {
                payerDocNumber = pedidoInfo.getClienteDocumento().trim();
            }
        }

        // D. Prioridad 4: Datos del usuario autenticado en Auth Service
        UserClientResponse userInfo = null;
        if (effectiveUsuarioId > 0) {
            try {
                userInfo = authServiceClient.getUsuario(effectiveUsuarioId).orElse(null);
                if (userInfo != null) {
                    if (payerEmail == null && userInfo.getEmail() != null && !userInfo.getEmail().isBlank()) {
                        payerEmail = userInfo.getEmail().trim();
                    }
                    if (payerFirstName == null && userInfo.getNombres() != null && !userInfo.getNombres().isBlank()) {
                        payerFirstName = userInfo.getNombres().trim();
                    }
                    if (payerLastName == null && userInfo.getApellidos() != null
                            && !userInfo.getApellidos().isBlank()) {
                        payerLastName = userInfo.getApellidos().trim();
                    }
                    if (payerPhone == null && userInfo.getTelefono() != null && !userInfo.getTelefono().isBlank()) {
                        payerPhone = userInfo.getTelefono().trim();
                    }
                    if (payerDocNumber == null && userInfo.getNumeroDocumento() != null
                            && !userInfo.getNumeroDocumento().isBlank()) {
                        payerDocNumber = userInfo.getNumeroDocumento().trim();
                    }
                    payerAddress = mergeAddressFromUser(payerAddress, userInfo);
                }
            } catch (Exception ex) {
                log.warn("No se pudo obtener datos del usuario desde Auth: {}", ex.getMessage());
            }
        }

        // E. Prioridad 5: additional_info provisto explícitamente en el request
        if (request.getAdditionalInfo() != null && request.getAdditionalInfo().getPayer() != null) {
            var ap = request.getAdditionalInfo().getPayer();
            if (ap.getAddress() != null) {
                payerAddress = mergeAddressFromDto(payerAddress, ap.getAddress());
            }
            if (ap.getPhone() != null && !ap.getPhone().isBlank() && payerPhone == null) {
                payerPhone = ap.getPhone().trim();
            }
            if (ap.getPhoneAreaCode() != null && !ap.getPhoneAreaCode().isBlank()
                    && (payerPhoneAreaCode == null || "57".equals(payerPhoneAreaCode))) {
                payerPhoneAreaCode = ap.getPhoneAreaCode().trim();
            }
        }

        // Si el primer nombre contiene el nombre completo y no hay apellido, separar
        // adecuadamente
        if (payerFirstName != null && (payerLastName == null || payerLastName.isBlank())) {
            String[] parts = payerFirstName.trim().split("\\s+", 2);
            if (parts.length > 1) {
                payerFirstName = parts[0];
                payerLastName = parts[1];
            }
        }

        // Si aún falta apellido, intentar recuperarlo de los datos de usuario en Auth
        if ((payerLastName == null || payerLastName.isBlank()) && userInfo != null && userInfo.getApellidos() != null
                && !userInfo.getApellidos().isBlank()) {
            payerLastName = userInfo.getApellidos().trim();
        }

        if (payerEmail == null || payerEmail.isBlank()) {
            payerEmail = (usuarioId != null && usuarioId > 0)
                    ? "cliente_" + usuarioId + "@daviarena.com"
                    : (grupoPagoUsuario != null && grupoPagoUsuario.getGrupoPago() != null
                            ? "guest.grupo" + grupoPagoUsuario.getGrupoPago().getId() + "@beathub.com"
                            : "guest_" + System.currentTimeMillis() + "@beathub.com");
        }
        if (payerFirstName == null || payerFirstName.isBlank()) {
            payerFirstName = "Cliente";
        }
        if (payerLastName == null || payerLastName.isBlank()) {
            payerLastName = "Invitado";
        }

        // Sanitizar teléfono para PSE y Mercado Pago (separar estrictamente código de
        // área y número local sin prefijos duplicados)
        if (payerPhone != null && !payerPhone.isBlank()) {
            String[] cleanPhone = sanitizePhone(payerPhone, payerPhoneAreaCode);
            payerPhoneAreaCode = cleanPhone[0];
            payerPhone = cleanPhone[1];
        }

        MpOrderRequest.Payer.PayerBuilder payerBuilder = MpOrderRequest.Payer.builder()
                .email(payerEmail)
                .firstName(payerFirstName)
                .lastName(payerLastName);

        if (payerPhone != null && !payerPhone.isBlank()) {
            payerBuilder.phone(MpOrderRequest.Phone.builder()
                    .areaCode(payerPhoneAreaCode)
                    .number(payerPhone)
                    .build());
        }

        if (payerAddress != null) {
            String sanitizedNum = sanitizeStreetNumber(
                    payerAddress.getStreetNumber(),
                    payerAddress.getStreetName(),
                    payerAddress.getZipCode());
            payerAddress.setStreetNumber(sanitizedNum);

            if ((payerAddress.getNeighborhood() == null || payerAddress.getNeighborhood().isBlank())
                    && payerAddress.getCity() != null && !payerAddress.getCity().isBlank()) {
                payerAddress.setNeighborhood(payerAddress.getCity().trim());
            }
            payerBuilder.address(payerAddress);
        }

        // Validación estricta anti-error Mercado Pago:
        // Si el documento es un ssoId (UUID o formato no documento) o coincide con el
        // ssoId del usuario,
        // no enviarlo para evitar el error de validación 400 de Mercado Pago.
        if (payerDocNumber != null) {
            boolean isInvalidDoc = payerDocNumber.isBlank()
                    || payerDocNumber.matches("^[0-9a-fA-F-]{32,36}$")
                    || payerDocNumber.toLowerCase().startsWith("tbl_")
                    || (userInfo != null && userInfo.getSsoId() != null
                            && payerDocNumber.equalsIgnoreCase(userInfo.getSsoId()));
            if (isInvalidDoc) {
                log.warn(
                        "[MercadoPago] Documento del cliente '{}' corresponde a un identificador ssoId/UUID no admisible por Mercado Pago. Omitiendo campo identification.",
                        payerDocNumber);
                payerDocNumber = null;
            }
        }

        if (payerDocNumber != null && !payerDocNumber.isBlank()) {
            payerBuilder.identification(MpOrderRequest.Identification.builder()
                    .type(normalizeIdentificationType(payerDocType,
                            userInfo != null ? userInfo.getTipoDocumentoId() : null))
                    .number(payerDocNumber)
                    .build());
        }

        MpOrderRequest.Payer payer = payerBuilder.build();

        // 4. Mapear �tems de la compra para homologaci�n Mercado Pago
        String currency = (mercadoPagoProperties.getCurrency() != null
                && !mercadoPagoProperties.getCurrency().isBlank())
                        ? mercadoPagoProperties.getCurrency()
                        : "COP";
        boolean noDecimals = "COP".equalsIgnoreCase(currency) || "CLP".equalsIgnoreCase(currency);

        List<MpOrderRequest.Item> mpItems = new ArrayList<>();
        boolean esPagoGrupal = request.getGrupoPagoUsuarioId() != null
                || (request.getTipoPagoId() != null && request.getTipoPagoId() == 2);

        String formattedTotalAmount = noDecimals
                ? request.getMonto().setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
                : request.getMonto().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();

        // Factor de descuento para productos cuando aplica promoción Davivienda (no
        // afecta servicios ni cargos)
        BigDecimal discountFactor = BigDecimal.ONE;
        if (mpAccount.isDavivienda()) {
            BigDecimal discountPct = mercadoPagoProperties.getDaviviendaDiscountPercentage();
            if (discountPct != null && discountPct.compareTo(BigDecimal.ZERO) > 0) {
                discountFactor = BigDecimal.ONE
                        .subtract(discountPct.divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP));
            }
        }

        if (esPagoGrupal) {
            String itemDescription = (request.getDescription() != null && !request.getDescription().isBlank())
                    ? request.getDescription()
                    : "Aporte Vaca Pedido #" + request.getPedidoId();
            mpItems.add(MpOrderRequest.Item.builder()
                    .externalCode("VACA-" + (request.getGrupoPagoUsuarioId() != null ? request.getGrupoPagoUsuarioId()
                            : request.getPedidoId()))
                    .title(itemDescription)
                    .description(itemDescription)
                    .categoryId("services")
                    .quantity(1)
                    .unitPrice(formattedTotalAmount)
                    .build());
        } else if (request.getItems() != null && !request.getItems().isEmpty()) {
            // Evaluar si los ítems de request ya vienen con descuento aplicado desde el
            // cliente
            BigDecimal sumItemsBrutos = BigDecimal.ZERO;
            for (var it : request.getItems()) {
                BigDecimal p = it.getUnitPrice() != null ? it.getUnitPrice() : BigDecimal.ZERO;
                int q = it.getQuantity() != null && it.getQuantity() > 0 ? it.getQuantity() : 1;
                sumItemsBrutos = sumItemsBrutos.add(p.multiply(BigDecimal.valueOf(q)));
            }
            boolean itemsYaTienenDescuento = mpAccount.isDavivienda()
                    && sumItemsBrutos.compareTo(request.getMonto()) <= 0;

            for (int i = 0; i < request.getItems().size(); i++) {
                var it = request.getItems().get(i);
                BigDecimal unitPrice = it.getUnitPrice() != null ? it.getUnitPrice() : BigDecimal.ZERO;
                String catId = it.getCategoryId() != null && !it.getCategoryId().isBlank()
                        ? it.getCategoryId()
                        : "food_and_drink";
                String extCode = it.getExternalCode() != null && !it.getExternalCode().isBlank()
                        ? it.getExternalCode()
                        : "ITEM-" + (i + 1);

                // Aplicar descuento 10% únicamente a productos (excluyendo tarifas y servicios)
                boolean esServicio = "services".equalsIgnoreCase(catId) || extCode.toUpperCase().startsWith("FEE");
                if (mpAccount.isDavivienda() && !esServicio && !itemsYaTienenDescuento
                        && discountFactor.compareTo(BigDecimal.ONE) < 0) {
                    unitPrice = unitPrice.multiply(discountFactor);
                }

                String unitPriceStr = noDecimals
                        ? unitPrice.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
                        : unitPrice.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();

                mpItems.add(MpOrderRequest.Item.builder()
                        .externalCode(extCode)
                        .title(it.getTitle() != null ? it.getTitle() : "Producto " + (i + 1))
                        .description(it.getDescription() != null ? it.getDescription() : it.getTitle())
                        .categoryId(catId)
                        .pictureUrl(it.getPictureUrl())
                        .quantity(it.getQuantity() != null && it.getQuantity() > 0 ? it.getQuantity() : 1)
                        .unitPrice(unitPriceStr)
                        .eventDate(it.getEventDate())
                        .build());
            }
        } else if (pedidoInfo != null && ((pedidoInfo.getItems() != null && !pedidoInfo.getItems().isEmpty())
                || (pedidoInfo.getSubpedidos() != null && !pedidoInfo.getSubpedidos().isEmpty()))) {
            List<PedidoClientResponse.CarritoItemClientResponse> allOrderItems = new ArrayList<>();
            if (pedidoInfo.getItems() != null) {
                allOrderItems.addAll(pedidoInfo.getItems());
            }
            if (pedidoInfo.getSubpedidos() != null) {
                for (PedidoClientResponse sub : pedidoInfo.getSubpedidos()) {
                    if (sub.getItems() != null) {
                        allOrderItems.addAll(sub.getItems());
                    }
                }
            }
            for (var it : allOrderItems) {
                BigDecimal unitPrice = it.getPrecioUnitario() != null ? it.getPrecioUnitario() : BigDecimal.ZERO;
                // Descuento Davivienda sobre productos detallados
                if (mpAccount.isDavivienda() && discountFactor.compareTo(BigDecimal.ONE) < 0) {
                    unitPrice = unitPrice.multiply(discountFactor);
                }

                String unitPriceStr = noDecimals
                        ? unitPrice.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
                        : unitPrice.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
                String extCode = it.getTcposArticuloId() != null && !it.getTcposArticuloId().isBlank()
                        ? it.getTcposArticuloId()
                        : "ITEM-" + it.getId();
                String catId = it.getTcposCategoriaId() != null && !it.getTcposCategoriaId().isBlank()
                        ? it.getTcposCategoriaId()
                        : "food_and_drink";

                mpItems.add(MpOrderRequest.Item.builder()
                        .externalCode(extCode)
                        .title(it.getNombreArticulo() != null ? it.getNombreArticulo() : "Producto")
                        .description(it.getShopNombre() != null ? it.getShopNombre() : it.getNombreArticulo())
                        .categoryId(catId)
                        .quantity(it.getCantidad() != null && it.getCantidad() > 0 ? it.getCantidad() : 1)
                        .unitPrice(unitPriceStr)
                        .build());
            }
        }

        // Si el pedido tiene tarifa de servicio o cargos adicionales, incluirlos como
        // ítem de servicio
        if (pedidoInfo != null) {
            BigDecimal totalCargoServicio = pedidoInfo.getCargoServicio() != null ? pedidoInfo.getCargoServicio()
                    : BigDecimal.ZERO;
            if (pedidoInfo.getSubpedidos() != null) {
                for (var sub : pedidoInfo.getSubpedidos()) {
                    if (sub.getCargoServicio() != null) {
                        totalCargoServicio = totalCargoServicio.add(sub.getCargoServicio());
                    }
                }
            }
            boolean yaTieneServicio = mpItems.stream().anyMatch(it -> "services".equalsIgnoreCase(it.getCategoryId())
                    || (it.getExternalCode() != null && it.getExternalCode().toUpperCase().startsWith("FEE")));
            if (totalCargoServicio.compareTo(BigDecimal.ZERO) > 0 && !yaTieneServicio) {
                String feeStr = noDecimals
                        ? totalCargoServicio.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
                        : totalCargoServicio.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
                mpItems.add(MpOrderRequest.Item.builder()
                        .externalCode("FEE-01")
                        .title("Tarifa de servicio / Entrega")
                        .description("Cargo por servicio y logística delivery")
                        .categoryId("services")
                        .quantity(1)
                        .unitPrice(feeStr)
                        .build());
            }
        }

        if (mpItems.isEmpty()) {
            String itemDescription = (request.getDescription() != null && !request.getDescription().isBlank())
                    ? request.getDescription()
                    : "Pedido BeatHub Delivery #" + request.getPedidoId();
            mpItems.add(MpOrderRequest.Item.builder()
                    .externalCode("PED-" + request.getPedidoId())
                    .title(itemDescription)
                    .description(itemDescription)
                    .categoryId("food_and_drink")
                    .quantity(1)
                    .unitPrice(formattedTotalAmount)
                    .build());
        } else if (esPagoGrupal) {
            if (pedidoPago != null) {
                BigDecimal syncedAmount = new BigDecimal(formattedTotalAmount);
                if (pedidoPago.getMonto() == null || pedidoPago.getMonto().compareTo(syncedAmount) != 0) {
                    pedidoPago.setMonto(syncedAmount);
                    pedidoPagoRepository.save(pedidoPago);
                }
            }
        } else {
            // Asegurar que la suma exacta de los items coincida exactamente con
            // formattedTotalAmount requerido por Mercado Pago Orders
            BigDecimal totalItemsSum = BigDecimal.ZERO;
            for (var it : mpItems) {
                BigDecimal p = new BigDecimal(it.getUnitPrice());
                BigDecimal q = BigDecimal.valueOf(it.getQuantity());
                totalItemsSum = totalItemsSum.add(p.multiply(q));
            }

            BigDecimal diff = request.getMonto().subtract(totalItemsSum);
            if (diff.compareTo(BigDecimal.ZERO) != 0) {
                boolean tieneItemServicio = mpItems.stream().anyMatch(it -> "services"
                        .equalsIgnoreCase(it.getCategoryId())
                        || (it.getExternalCode() != null && it.getExternalCode().toUpperCase().startsWith("FEE")));

                if (diff.compareTo(BigDecimal.ZERO) > 0 && !tieneItemServicio) {
                    String diffStr = noDecimals
                            ? diff.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
                            : diff.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
                    mpItems.add(MpOrderRequest.Item.builder()
                            .externalCode("FEE-01")
                            .title("Tarifa de servicio / Entrega")
                            .description("Cargo por servicio y logística delivery")
                            .categoryId("services")
                            .quantity(1)
                            .unitPrice(diffStr)
                            .build());
                } else if (!mpItems.isEmpty()) {
                    // Buscar un ítem con quantity == 1 (preferiblemente tarifa de servicio) para
                    // absorber la diferencia
                    MpOrderRequest.Item itemToAdjust = null;
                    for (var it : mpItems) {
                        if (("services".equalsIgnoreCase(it.getCategoryId()) || (it.getExternalCode() != null
                                && it.getExternalCode().toUpperCase().startsWith("FEE")))
                                && it.getQuantity() == 1) {
                            itemToAdjust = it;
                            break;
                        }
                    }
                    if (itemToAdjust == null) {
                        for (var it : mpItems) {
                            if (it.getQuantity() == 1) {
                                itemToAdjust = it;
                                break;
                            }
                        }
                    }
                    if (itemToAdjust == null) {
                        itemToAdjust = mpItems.get(mpItems.size() - 1);
                    }

                    BigDecimal currentUnit = new BigDecimal(itemToAdjust.getUnitPrice());
                    BigDecimal adjustedUnit = currentUnit.add(diff.divide(
                            BigDecimal.valueOf(itemToAdjust.getQuantity()), noDecimals ? 0 : 2, RoundingMode.HALF_UP));
                    if (adjustedUnit.compareTo(BigDecimal.ZERO) > 0) {
                        String adjustedStr = noDecimals
                                ? adjustedUnit.setScale(0, java.math.RoundingMode.HALF_UP).toPlainString()
                                : adjustedUnit.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
                        itemToAdjust.setUnitPrice(adjustedStr);
                    }
                }
            }

            // Recalcular matemáticamente la suma final exacta de los ítems:
            // Mercado Pago exige con rigor que total_amount == sum(items.unit_price *
            // quantity)
            BigDecimal finalItemsSum = BigDecimal.ZERO;
            for (var it : mpItems) {
                BigDecimal p = new BigDecimal(it.getUnitPrice());
                BigDecimal q = BigDecimal.valueOf(it.getQuantity());
                finalItemsSum = finalItemsSum.add(p.multiply(q));
            }
            formattedTotalAmount = noDecimals
                    ? finalItemsSum.setScale(0, RoundingMode.HALF_UP).toPlainString()
                    : finalItemsSum.setScale(2, RoundingMode.HALF_UP).toPlainString();

            if (pedidoPago != null) {
                pedidoPago.setMonto(new BigDecimal(formattedTotalAmount));
                pedidoPagoRepository.save(pedidoPago);
            }
        }

        String statementDesc = (request.getStatementDescriptor() != null && !request.getStatementDescriptor().isBlank())
                ? request.getStatementDescriptor().trim()
                : (mpAccount.isDavivienda()
                        ? mercadoPagoProperties.resolveStatementDescriptor(mpAccount)
                        : resolveDefaultStatementDescriptor(arenaId));

        if (statementDesc == null || statementDesc.isBlank()) {
            statementDesc = "BiteUp DAVI";
        }

        if (statementDesc != null) {
            String lower = statementDesc.toLowerCase();
            if (lower.contains("daviarena") || lower.contains("daviar")) {
                statementDesc = "BiteUp DAVI";
            } else if (statementDesc.length() > 13) {
                statementDesc = statementDesc.substring(0, 13).trim();
            }
        }

        MpOrderRequest.OnlineConfig onlineConfig = MpOrderRequest.OnlineConfig.builder()
                .successUrl(returnUrl)
                .failureUrl(failUrl)
                .pendingUrl(returnUrl)
                .autoReturn("approved")
                .build();

        MpOrderRequest.Config config = MpOrderRequest.Config.builder()
                .statementDescriptor(statementDesc)
                .online(onlineConfig)
                .build();

        // 5. Construir additional_info (Datos de industria recomendados para
        // homologación Checkout Pro)
        String payerRegistrationDate = null;
        if (request.getAdditionalInfo() != null && request.getAdditionalInfo().getPayer() != null
                && request.getAdditionalInfo().getPayer().getRegistrationDate() != null) {
            payerRegistrationDate = request.getAdditionalInfo().getPayer().getRegistrationDate().trim();
        } else if (request.getPayer() != null && request.getPayer().getRegistrationDate() != null) {
            payerRegistrationDate = request.getPayer().getRegistrationDate().trim();
        } else if (request.getExtraParams() != null && request.getExtraParams().get("registration_date") != null) {
            payerRegistrationDate = String.valueOf(request.getExtraParams().get("registration_date")).trim();
        } else if (request.getExtraParams() != null && request.getExtraParams().get("registrationDate") != null) {
            payerRegistrationDate = String.valueOf(request.getExtraParams().get("registrationDate")).trim();
        } else if (userInfo != null && userInfo.getCreacionFecha() != null) {
            payerRegistrationDate = userInfo.getCreacionFecha().atZone(java.time.ZoneId.of("America/Bogota"))
                    .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } else if (effectiveUsuarioId > 0) {
            payerRegistrationDate = obtenerFechaRegistroUsuarioAuth(effectiveUsuarioId);
        }

        Boolean isPrimeUser = null;
        if (request.getAdditionalInfo() != null && request.getAdditionalInfo().getPayer() != null
                && request.getAdditionalInfo().getPayer().getIsPrimeUser() != null) {
            isPrimeUser = request.getAdditionalInfo().getPayer().getIsPrimeUser();
        } else if (request.getPayer() != null && request.getPayer().getIsPrimeUser() != null) {
            isPrimeUser = request.getPayer().getIsPrimeUser();
        } else if (request.getExtraParams() != null && request.getExtraParams().containsKey("is_prime_user")) {
            isPrimeUser = Boolean.parseBoolean(String.valueOf(request.getExtraParams().get("is_prime_user")));
        } else if (request.getExtraParams() != null && request.getExtraParams().containsKey("isPrimeUser")) {
            isPrimeUser = Boolean.parseBoolean(String.valueOf(request.getExtraParams().get("isPrimeUser")));
        }

        Boolean isFirstPurchaseOnline = null;
        String payerLastPurchase = null;

        if (request.getAdditionalInfo() != null && request.getAdditionalInfo().getPayer() != null) {
            if (request.getAdditionalInfo().getPayer().getIsFirstPurchaseOnline() != null) {
                isFirstPurchaseOnline = request.getAdditionalInfo().getPayer().getIsFirstPurchaseOnline();
            }
            if (request.getAdditionalInfo().getPayer().getLastPurchase() != null) {
                payerLastPurchase = request.getAdditionalInfo().getPayer().getLastPurchase().trim();
            }
        }
        if (request.getPayer() != null) {
            if (isFirstPurchaseOnline == null && request.getPayer().getIsFirstPurchaseOnline() != null) {
                isFirstPurchaseOnline = request.getPayer().getIsFirstPurchaseOnline();
            }
            if (payerLastPurchase == null && request.getPayer().getLastPurchase() != null) {
                payerLastPurchase = request.getPayer().getLastPurchase().trim();
            }
        }
        if (request.getExtraParams() != null) {
            if (isFirstPurchaseOnline == null && request.getExtraParams().containsKey("is_first_purchase_online")) {
                isFirstPurchaseOnline = Boolean
                        .parseBoolean(String.valueOf(request.getExtraParams().get("is_first_purchase_online")));
            }
            if (isFirstPurchaseOnline == null && request.getExtraParams().containsKey("isFirstPurchaseOnline")) {
                isFirstPurchaseOnline = Boolean
                        .parseBoolean(String.valueOf(request.getExtraParams().get("isFirstPurchaseOnline")));
            }
            if (payerLastPurchase == null && request.getExtraParams().get("last_purchase") != null) {
                payerLastPurchase = String.valueOf(request.getExtraParams().get("last_purchase")).trim();
            }
            if (payerLastPurchase == null && request.getExtraParams().get("lastPurchase") != null) {
                payerLastPurchase = String.valueOf(request.getExtraParams().get("lastPurchase")).trim();
            }
        }

        if (effectiveUsuarioId > 0) {
            final Long currentPagoId = pedidoPago.getId();
            List<PedidoPago> prevPagos = pedidoPagoRepository.findByUsuarioId(effectiveUsuarioId);
            long approvedCount = 0;
            PedidoPago lastApprovedPago = null;

            for (PedidoPago p : prevPagos) {
                if (p.getId() != null && !p.getId().equals(currentPagoId)
                        && Integer.valueOf(PedidoPago.ESTADO_APROBADO).equals(p.getEstadoId())) {
                    approvedCount++;
                    if (lastApprovedPago == null || (p.getCreacionFecha() != null
                            && (lastApprovedPago.getCreacionFecha() == null
                                    || p.getCreacionFecha().isAfter(lastApprovedPago.getCreacionFecha())))) {
                        lastApprovedPago = p;
                    }
                }
            }

            if (isFirstPurchaseOnline == null) {
                isFirstPurchaseOnline = (approvedCount == 0);
            }

            if (payerLastPurchase == null && lastApprovedPago != null && lastApprovedPago.getCreacionFecha() != null) {
                payerLastPurchase = lastApprovedPago.getCreacionFecha().atZone(java.time.ZoneId.of("America/Bogota"))
                        .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }
        }

        // Fecha de registro del pagador: Proviene estrictamente del registro del
        // usuario (auth.usuario.creacion_fecha)
        if (payerRegistrationDate == null && effectiveUsuarioId > 0) {
            payerRegistrationDate = obtenerFechaRegistroUsuarioAuth(effectiveUsuarioId);
        }

        // Usuario registrado / prime (Recomendado en Checklist Homologación)
        if (isPrimeUser == null) {
            isPrimeUser = (effectiveUsuarioId > 0);
        }

        // Primera compra online (Recomendado en Checklist Homologación)
        if (isFirstPurchaseOnline == null) {
            isFirstPurchaseOnline = (effectiveUsuarioId <= 0);
        }

        String authenticationType = null;
        if (request.getAdditionalInfo() != null && request.getAdditionalInfo().getPayer() != null
                && request.getAdditionalInfo().getPayer().getAuthenticationType() != null) {
            authenticationType = request.getAdditionalInfo().getPayer().getAuthenticationType().trim();
        } else if (request.getPayer() != null && request.getPayer().getAuthenticationType() != null) {
            authenticationType = request.getPayer().getAuthenticationType().trim();
        } else if (request.getExtraParams() != null && request.getExtraParams().get("authentication_type") != null) {
            authenticationType = String.valueOf(request.getExtraParams().get("authentication_type")).trim();
        } else if (request.getExtraParams() != null && request.getExtraParams().get("authenticationType") != null) {
            authenticationType = String.valueOf(request.getExtraParams().get("authenticationType")).trim();
        } else if (userInfo != null && userInfo.getSsoProvider() != null && !userInfo.getSsoProvider().isBlank()) {
            authenticationType = userInfo.getSsoProvider().trim();
        }

        // Mercado Pago Orders API exige para 'payer.authentication_type' uno de los
        // valores enum: 'MOBILE' o 'WEB'
        String normalizedAuthType = "WEB";
        if (authenticationType != null && !authenticationType.isBlank()) {
            String upper = authenticationType.toUpperCase();
            if (upper.contains("MOBILE") || upper.contains("APP") || upper.contains("ANDROID")
                    || upper.contains("IOS")) {
                normalizedAuthType = "MOBILE";
            } else {
                normalizedAuthType = "WEB";
            }
        }

        String clientIp = null;
        if (request.getAdditionalInfo() != null && request.getAdditionalInfo().getIpAddress() != null) {
            clientIp = request.getAdditionalInfo().getIpAddress().trim();
        } else if (request.getExtraParams() != null && request.getExtraParams().get("ip_address") != null) {
            clientIp = String.valueOf(request.getExtraParams().get("ip_address")).trim();
        } else if (request.getExtraParams() != null && request.getExtraParams().get("ipAddress") != null) {
            clientIp = String.valueOf(request.getExtraParams().get("ipAddress")).trim();
        }

        // Construir additional_info según el esquema estricto de Mercado Pago Orders
        // API (v1/orders)
        // Solo permite propiedades planas como 'payer.registration_date',
        // 'payer.authentication_type', etc.
        Map<String, Object> additionalInfo = new LinkedHashMap<>();
        if (payerRegistrationDate != null && !payerRegistrationDate.isBlank()) {
            additionalInfo.put("payer.registration_date", payerRegistrationDate);
        }
        additionalInfo.put("payer.authentication_type", normalizedAuthType);
        additionalInfo.put("payer.is_prime_user", isPrimeUser != null ? isPrimeUser : false);
        additionalInfo.put("payer.is_first_purchase_online",
                isFirstPurchaseOnline != null ? isFirstPurchaseOnline : true);
        if (payerLastPurchase != null && !payerLastPurchase.isBlank()) {
            additionalInfo.put("payer.last_purchase", payerLastPurchase);
        }
        String sanitizedIp = sanitizeIpAddress(clientIp);
        if (sanitizedIp != null) {
            additionalInfo.put("payer.ip_address", sanitizedIp);
        }

        MpOrderRequest orderReq = MpOrderRequest.builder()
                .type("online")
                .processingMode("manual")
                .captureMode("automatic")
                .externalReference(referenciaPago)
                .totalAmount(formattedTotalAmount)
                .description(request.getDescription() != null ? request.getDescription()
                        : "Pago Pedido " + request.getPedidoId() + " DAVIarena")
                .items(mpItems)
                .payer(payer)
                .additionalInfo(additionalInfo.isEmpty() ? null : additionalInfo)
                .config(config)
                .build();

        // 5. Invocar POST /v1/orders en Mercado Pago (API Oficial Orders con Checkout
        // Pro)
        MpOrderResponse mpResp = mercadoPagoClient.createOrder(orderReq, arenaId, usuarioId, null, mpAccount);

        String checkoutUrl = mpResp.getCheckoutUrl() != null && !mpResp.getCheckoutUrl().isBlank()
                ? mpResp.getCheckoutUrl()
                : mpResp.resolveCheckoutUrl(mercadoPagoProperties.isSandbox());

        pedidoPago.setMpOrderId(mpResp.getId());
        pedidoPago.setInitPoint(checkoutUrl);
        pedidoPago.setFormUrl(checkoutUrl);
        pedidoPagoRepository.save(pedidoPago);

        log.info("[MercadoPagoServiceImpl] Order #{} creada en MP con ID: {}, URL Checkout: {}",
                pedidoPago.getId(), mpResp.getId(), checkoutUrl);

        return PaymentInitResponse.builder()
                .pedidoPagoId(pedidoPago.getId())
                .pedidoId(pedidoPago.getPedidoId())
                .referenciaPago(referenciaPago)
                .orderId(mpResp.getId()) // ID unificado de la orden en Mercado Pago
                .formUrl(checkoutUrl)
                .monto(pedidoPago.getMonto())
                .moneda(pedidoPago.getMoneda())
                .estadoId(pedidoPago.getEstadoId())
                .estadoDescripcion("INICIADO")
                .build();
    }

    @Override
    @Transactional
    public PaymentStatusResponse queryOrderStatus(Long pedidoPagoId, String arenaId, Long usuarioId) {
        PedidoPago pedidoPago = pedidoPagoRepository.findById(pedidoPagoId)
                .orElseThrow(
                        () -> new ResourceNotFoundException("PedidoPago con ID " + pedidoPagoId + " no encontrado"));

        return syncAndMapOrderStatus(pedidoPago, arenaId, usuarioId);
    }

    @Override
    @Transactional
    public PaymentStatusResponse queryOrderByReference(String referenciaPago, String arenaId, Long usuarioId) {
        PedidoPago pedidoPago = pedidoPagoRepository.findByReferenciaPago(referenciaPago)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "PedidoPago con referencia " + referenciaPago + " no encontrado"));

        return syncAndMapOrderStatus(pedidoPago, arenaId, usuarioId);
    }

    @Override
    @Transactional
    public PaymentStatusResponse queryOrderByMpOrderId(String mpOrderId, String arenaId, Long usuarioId) {
        PedidoPago pedidoPago = pedidoPagoRepository.findByMpOrderId(mpOrderId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "PedidoPago con MP Order ID " + mpOrderId + " no encontrado"));

        return syncAndMapOrderStatus(pedidoPago, arenaId, usuarioId);
    }

    @Override
    @Transactional
    public PaymentStatusResponse queryOrderByPedidoId(Long pedidoId, String arenaId, Long usuarioId) {
        List<PedidoPago> pagos = pedidoPagoRepository.findByPedidoId(pedidoId);
        if (pagos.isEmpty()) {
            throw new ResourceNotFoundException("No se encontró registro de pago para el pedido " + pedidoId);
        }
        LocalDateTime retryCutoff = LocalDateTime.now().minusMinutes(60);
        PaymentStatusResponse approvedResponse = null;
        PaymentStatusResponse lastResponse = null;
        for (PedidoPago p : pagos) {
            if (isSyncableStatus(p, retryCutoff)) {
                PaymentStatusResponse resp = syncAndMapOrderStatus(p, arenaId, usuarioId, false);
                lastResponse = resp;
                if (resp != null && (Integer.valueOf(PedidoPago.ESTADO_APROBADO).equals(resp.getEstadoId())
                        || Integer.valueOf(2).equals(resp.getEstadoId()))) {
                    approvedResponse = resp;
                }
            }
        }
        if (approvedResponse != null) {
            return approvedResponse;
        }
        if (lastResponse == null) {
            PedidoPago masReciente = pagos.get(pagos.size() - 1);
            lastResponse = syncAndMapOrderStatus(masReciente, arenaId, usuarioId, false);
        }
        return lastResponse;
    }

    private boolean isSyncableStatus(PedidoPago p, LocalDateTime retryCutoff) {
        if (p == null || p.getEstadoId() == null) {
            return false;
        }
        int st = p.getEstadoId();
        if (st == PedidoPago.ESTADO_INICIADO || st == 1) {
            return true;
        }
        // En Mercado Pago Checkout Pro, tras un rechazo (ej. cc_rejected_other_reason),
        // el usuario puede reintentar con otra tarjeta en la misma sesión/orden.
        if (st == PedidoPago.ESTADO_RECHAZADO || st == 3) {
            return p.getCreacionFecha() == null || !p.getCreacionFecha().isBefore(retryCutoff);
        }
        return false;
    }

    private boolean isApprovedEstado(Integer estadoId) {
        return Integer.valueOf(PedidoPago.ESTADO_APROBADO).equals(estadoId) || Integer.valueOf(2).equals(estadoId);
    }

    private PaymentStatusResponse syncAndMapOrderStatus(PedidoPago pedidoPago, String arenaId, Long usuarioId) {
        return syncAndMapOrderStatus(pedidoPago, arenaId, usuarioId, false);
    }

    private PaymentStatusResponse syncAndMapOrderStatus(PedidoPago pedidoPago, String arenaId, Long usuarioId,
            boolean bypassCooldown) {
        String resolvedMedioPago = null;
        String resolvedTerminal = "MERCADOPAGO";

        // Cortocircuito defensivo: si el pago ya está aprobado o reversado en base de
        // datos, evitar llamadas síncronas a Mercado Pago
        boolean yaAprobado = isApprovedEstado(pedidoPago.getEstadoId())
                || Integer.valueOf(PedidoPago.ESTADO_REVERSADO).equals(pedidoPago.getEstadoId());

        // Throttle ligero por pedidoPagoId para polling del frontend (los Webhooks
        // SIEMPRE hacen bypass)
        boolean enCooldown = false;
        Long pagoIdKey = pedidoPago.getId();
        if (!yaAprobado && pagoIdKey != null) {
            long nowMs = System.currentTimeMillis();
            if (!bypassCooldown) {
                Long lastSyncMs = lastExternalSyncByPagoId.get(pagoIdKey);
                if (lastSyncMs != null && (nowMs - lastSyncMs) < EXTERNAL_SYNC_COOLDOWN_MS) {
                    enCooldown = true;
                    log.debug("[MercadoPagoServiceImpl] Omitiendo consulta externa por cooldown ({}ms) para pagoId={}",
                            (nowMs - lastSyncMs), pagoIdKey);
                }
            }
            if (!enCooldown) {
                if (lastExternalSyncByPagoId.size() >= MAX_SYNC_CACHE_ENTRIES) {
                    lastExternalSyncByPagoId.clear();
                }
                lastExternalSyncByPagoId.put(pagoIdKey, nowMs);
            }
        }

        if (!yaAprobado && !enCooldown) {
            boolean sincronizado = false;
            Integer candidateEstadoId = null;
            String candidateRawStatus = null;
            String candidateStatusDetail = null;
            String candidateMedioPago = null;
            String candidateTerminal = "MERCADOPAGO";

            // 1. Si cuenta con mpOrderId (flujo principal de Mercado Pago Orders / Checkout
            // Pro), consultar orden directamente
            if (pedidoPago.getMpOrderId() != null && !pedidoPago.getMpOrderId().isBlank()) {
                try {
                    MpOrderResponse mpOrder = mercadoPagoClient.getOrder(pedidoPago.getMpOrderId(), arenaId, usuarioId,
                            pedidoPago.resolveMpAccount());
                    if (mpOrder != null) {
                        resolvedTerminal = mpOrder.resolveTerminalCode();
                        String status = mpOrder.getStatus();
                        String statusDetail = mpOrder.getStatusDetail();

                        var firstPayment = mpOrder.getFirstPayment();
                        String evalStatus = status;
                        String evalStatusDetail = statusDetail;

                        if (firstPayment != null) {
                            String authCode = firstPayment.resolveAuthorizationCode();
                            if (authCode != null && !authCode.isBlank()) {
                                pedidoPago.setAuthCode(authCode);
                            }
                            resolvedMedioPago = firstPayment.resolveFriendlyPaymentName();
                            if (firstPayment.getStatus() != null && !firstPayment.getStatus().isBlank()) {
                                evalStatus = firstPayment.getStatus();
                            }
                            if (firstPayment.getStatusDetail() != null && !firstPayment.getStatusDetail().isBlank()) {
                                evalStatusDetail = firstPayment.getStatusDetail();
                            }
                        }

                        int newEstadoId = mapMpStatusToEstadoId(evalStatus, evalStatusDetail);
                        if (newEstadoId == PedidoPago.ESTADO_APROBADO) {
                            if (firstPayment != null && firstPayment.getId() != null
                                    && !firstPayment.getId().isBlank()) {
                                pedidoPago.setMpPaymentId(firstPayment.getId());
                            }
                            pedidoPago.setActionCode(evalStatus);
                            pedidoPago.setActionCodeDescription(evalStatusDetail);
                            BigDecimal mpAmount = (firstPayment != null && firstPayment.getPaidAmount() != null)
                                    ? firstPayment.getPaidAmount()
                                    : (firstPayment != null && firstPayment.getAmount() != null
                                            ? firstPayment.getAmount()
                                            : mpOrder.getTotalAmount());
                            validatePaymentIntegrity(pedidoPago, mpAmount, mpOrder.getCurrencyId(),
                                    mpOrder.getExternalReference(), "v1/orders:" + pedidoPago.getMpOrderId());
                            syncRoundedMontoIfZeroDecimal(pedidoPago, mpAmount, mpOrder.getCurrencyId());
                            applyStateTransition(pedidoPago, newEstadoId, evalStatus, evalStatusDetail,
                                    resolvedMedioPago, resolvedTerminal);
                            if (isApprovedEstado(pedidoPago.getEstadoId())) {
                                sincronizado = true;
                            }
                        } else {
                            // No sobrescribir mpPaymentId existente (p. ej. de un reintento con otra
                            // tarjeta)
                            // ni emitir rechazo todavía antes de verificar pasos 2 y 3
                            if (firstPayment != null && pedidoPago.getMpPaymentId() == null) {
                                pedidoPago.setMpPaymentId(firstPayment.getId());
                            }
                            candidateEstadoId = newEstadoId;
                            candidateRawStatus = evalStatus;
                            candidateStatusDetail = evalStatusDetail;
                            candidateMedioPago = resolvedMedioPago;
                            candidateTerminal = resolvedTerminal;
                        }
                    }
                } catch (Exception ex) {
                    log.warn("[MercadoPagoServiceImpl] Consulta a v1/orders {} no aplicable o fallida: {}",
                            pedidoPago.getMpOrderId(), ex.getMessage());
                }
            }

            // 2. Si aún no está aprobado y cuenta con mpPaymentId (notificaciones directas
            // de pago, reintento con otra tarjeta o tokenización)
            if (!sincronizado && pedidoPago.getMpPaymentId() != null && !pedidoPago.getMpPaymentId().isBlank()) {
                try {
                    MpPaymentDetailResponse paymentDetail = mercadoPagoClient.getPayment(pedidoPago.getMpPaymentId(),
                            arenaId, usuarioId, pedidoPago.resolveMpAccount());
                    if (paymentDetail != null) {
                        String authCode = paymentDetail.resolveAuthorizationCode();
                        if (authCode != null && !authCode.isBlank()) {
                            pedidoPago.setAuthCode(authCode);
                        }
                        String detailMedioPago = paymentDetail.resolveFriendlyPaymentName();
                        if (detailMedioPago != null && !detailMedioPago.isBlank()) {
                            resolvedMedioPago = detailMedioPago;
                        }

                        int newEstadoId = mapMpStatusToEstadoId(paymentDetail.getStatus(),
                                paymentDetail.getStatusDetail());
                        if (newEstadoId == PedidoPago.ESTADO_APROBADO) {
                            pedidoPago.setActionCode(paymentDetail.getStatus());
                            pedidoPago.setActionCodeDescription(paymentDetail.getStatusDetail());
                            validatePaymentIntegrity(pedidoPago, paymentDetail.getTransactionAmount(),
                                    paymentDetail.getCurrencyId(), paymentDetail.getExternalReference(),
                                    "v1/payments:" + pedidoPago.getMpPaymentId());
                            syncRoundedMontoIfZeroDecimal(pedidoPago, paymentDetail.getTransactionAmount(),
                                    paymentDetail.getCurrencyId());
                            applyStateTransition(pedidoPago, newEstadoId, paymentDetail.getStatus(),
                                    paymentDetail.getStatusDetail(), resolvedMedioPago);
                            if (isApprovedEstado(pedidoPago.getEstadoId())) {
                                sincronizado = true;
                            }
                        } else {
                            candidateEstadoId = newEstadoId;
                            candidateRawStatus = paymentDetail.getStatus();
                            candidateStatusDetail = paymentDetail.getStatusDetail();
                            candidateMedioPago = resolvedMedioPago;
                            candidateTerminal = "MERCADOPAGO";
                        }
                    }
                } catch (Exception ex) {
                    log.warn("[MercadoPagoServiceImpl] Error consultando pago {}: {}", pedidoPago.getMpPaymentId(),
                            ex.getMessage());
                }
            }

            // 3. Fallback fundamental: buscar pago por referencia externa de Mercado Pago
            // (MP-ORD-...) — prioriza cualquier pago aprobado si el usuario reintentó con
            // otra tarjeta
            if (!sincronizado && pedidoPago.getReferenciaPago() != null && !pedidoPago.getReferenciaPago().isBlank()) {
                try {
                    List<MpPaymentDetailResponse> payments = mercadoPagoClient
                            .searchPaymentByExternalReference(pedidoPago.getReferenciaPago(), arenaId, usuarioId,
                                    pedidoPago.resolveMpAccount());
                    if (!payments.isEmpty()) {
                        MpPaymentDetailResponse p = payments.stream()
                                .filter(item -> mapMpStatusToEstadoId(item.getStatus(),
                                        item.getStatusDetail()) == PedidoPago.ESTADO_APROBADO)
                                .findFirst()
                                .orElse(payments.get(payments.size() - 1));
                        String authCode = p.resolveAuthorizationCode();
                        if (authCode != null && !authCode.isBlank()) {
                            pedidoPago.setAuthCode(authCode);
                        }
                        String searchMedioPago = p.resolveFriendlyPaymentName();
                        if (searchMedioPago != null && !searchMedioPago.isBlank()) {
                            resolvedMedioPago = searchMedioPago;
                        }

                        int newEstadoId = mapMpStatusToEstadoId(p.getStatus(), p.getStatusDetail());
                        if (newEstadoId == PedidoPago.ESTADO_APROBADO) {
                            if (p.getId() != null && !p.getId().isBlank()) {
                                pedidoPago.setMpPaymentId(p.getId());
                            }
                            pedidoPago.setActionCode(p.getStatus());
                            pedidoPago.setActionCodeDescription(p.getStatusDetail());
                            validatePaymentIntegrity(pedidoPago, p.getTransactionAmount(), p.getCurrencyId(),
                                    p.getExternalReference(), "v1/payments/search:" + p.getId());
                            syncRoundedMontoIfZeroDecimal(pedidoPago, p.getTransactionAmount(), p.getCurrencyId());
                            applyStateTransition(pedidoPago, newEstadoId, p.getStatus(), p.getStatusDetail(),
                                    resolvedMedioPago);
                            if (isApprovedEstado(pedidoPago.getEstadoId())) {
                                sincronizado = true;
                            }
                        } else {
                            if (pedidoPago.getMpPaymentId() == null && p.getId() != null && !p.getId().isBlank()) {
                                pedidoPago.setMpPaymentId(p.getId());
                            }
                            candidateEstadoId = newEstadoId;
                            candidateRawStatus = p.getStatus();
                            candidateStatusDetail = p.getStatusDetail();
                            candidateMedioPago = resolvedMedioPago;
                            candidateTerminal = "MERCADOPAGO";
                        }
                    }
                } catch (Exception ex) {
                    log.warn("[MercadoPagoServiceImpl] Error buscando pago por referencia {}: {}",
                            pedidoPago.getReferenciaPago(), ex.getMessage());
                }
            }

            // 4. Si ninguno de los 3 pasos confirmó aprobación, aplicar el estado candidato
            // una sola vez
            if (!sincronizado && candidateEstadoId != null) {
                pedidoPago.setActionCode(candidateRawStatus);
                pedidoPago.setActionCodeDescription(candidateStatusDetail);
                applyStateTransition(pedidoPago, candidateEstadoId, candidateRawStatus, candidateStatusDetail,
                        candidateMedioPago, candidateTerminal);
            }
        }

        if (resolvedMedioPago == null || resolvedMedioPago.isBlank()) {
            String descLower = pedidoPago.getActionCodeDescription() != null
                    ? pedidoPago.getActionCodeDescription().toLowerCase()
                    : "";
            if (descLower.contains("transfer") || descLower.contains("pse")) {
                resolvedMedioPago = "PSE / Transferencia bancaria";
            } else {
                resolvedMedioPago = "Tarjeta de crédito o débito";
            }
        }

        String resolvedAuth = pedidoPago.getAuthCode();
        if (resolvedAuth == null || resolvedAuth.isBlank()) {
            resolvedAuth = pedidoPago.getMpPaymentId();
        }
        if (resolvedAuth == null || resolvedAuth.isBlank()) {
            resolvedAuth = pedidoPago.getMpOrderId();
        }

        return PaymentStatusResponse.builder()
                .pedidoPagoId(pedidoPago.getId())
                .pedidoId(pedidoPago.getPedidoId())
                .referenciaPago(pedidoPago.getReferenciaPago())
                .orderId(pedidoPago.getMpOrderId()) // Mapeo unificado de orden para front
                .mdOrder(pedidoPago.getMpPaymentId())
                .monto(pedidoPago.getMonto())
                .moneda(pedidoPago.getMoneda())
                .estadoId(pedidoPago.getEstadoId())
                .estadoNombre(mapEstadoNombre(pedidoPago.getEstadoId()))
                .actionCode(pedidoPago.getActionCode())
                .actionCodeDescription(pedidoPago.getActionCodeDescription())
                .authCode(resolvedAuth)
                .autorizacion(resolvedAuth)
                .terminal(resolvedTerminal)
                .medioPago(resolvedMedioPago)
                .errorCode(pedidoPago.getErrorCode())
                .errorMessage(pedidoPago.getErrorMessage())
                .fechaPago(pedidoPago.getFechaPago())
                .build();
    }

    @Override
    @Transactional
    public PaymentTokenResponse payWithToken(PayWithTokenRequest request, String arenaId, Long usuarioId,
            String ipCliente) {
        String referenciaPago = "MP-REC-" + System.currentTimeMillis() + "-"
                + UUID.randomUUID().toString().substring(0, 6).toUpperCase();

        // 1. Buscar la tarjeta tokenizada guardada (Aislamiento estricto por usuario -
        // CRIT-05)
        TarjetaClientePago tarjeta = null;
        if (request.getBindingId().matches("\\d+")) {
            Long cardId = Long.valueOf(request.getBindingId());
            tarjeta = tarjetaClientePagoRepository
                    .findByIdAndClientePagoArenaIdAndClientePagoArenaUsuarioId(cardId, arenaId, usuarioId)
                    .or(() -> tarjetaClientePagoRepository.findByIdAndClientePagoArenaUsuarioId(cardId, usuarioId))
                    .orElse(null);
        }
        if (tarjeta == null) {
            tarjeta = tarjetaClientePagoRepository.findByMpCardId(request.getBindingId())
                    .or(() -> tarjetaClientePagoRepository.findByMpPaymentProfileId(request.getBindingId()))
                    .filter(t -> t.getClientePago() != null && usuarioId.equals(t.getClientePago().getArenaUsuarioId()))
                    .orElse(null);
        }
        if (tarjeta == null) {
            throw new PaymentException(
                    "No se encontró la tarjeta asociada o no pertenece al usuario autenticado: "
                            + request.getBindingId());
        }

        ClientePago cliente = tarjeta.getClientePago();
        if (cliente == null || cliente.getMpCustomerId() == null) {
            throw new PaymentException("El cliente de la tarjeta no tiene un perfil registrado en Mercado Pago");
        }

        // 2. Obtener o crear perfil de pago en Mercado Pago
        String paymentProfileId = tarjeta.getMpPaymentProfileId();
        if (paymentProfileId == null || paymentProfileId.isBlank()) {
            paymentProfileId = getOrCreatePaymentProfile(cliente.getMpCustomerId(), tarjeta, arenaId, usuarioId);
            tarjeta.setMpPaymentProfileId(paymentProfileId);
            tarjetaClientePagoRepository.save(tarjeta);
        }

        TipoPago tipoPago = tipoPagoRepository.findById(request.getTipoPagoId())
                .orElseGet(() -> tipoPagoRepository.findById(1).orElse(null));

        GrupoPagoUsuario grupoPagoUsuario = request.getGrupoPagoUsuarioId() != null
                ? grupoPagoUsuarioRepository.findById(request.getGrupoPagoUsuarioId()).orElse(null)
                : null;

        // BU-03 / CRIT-04: Validación estricta y sincronización del monto contra
        // Ordering en payWithToken (Fail-Closed)
        if (request.getPedidoId() != null) {
            PedidoClientResponse pedidoInfo;
            try {
                pedidoInfo = orderingClient.getPedido(request.getPedidoId(), null)
                        .orElseThrow(() -> new PaymentException(
                                "Pedido #" + request.getPedidoId() + " no encontrado en el servicio de órdenes."));
            } catch (PaymentException pe) {
                throw pe;
            } catch (Exception ex) {
                log.error("[BU-03] Error consultando Ordering para pedido #{}: {}", request.getPedidoId(),
                        ex.getMessage());
                throw new PaymentException("El servicio de órdenes no está disponible. No se puede iniciar el pago.");
            }

            if (pedidoInfo.getValorTotal() == null || pedidoInfo.getValorTotal().compareTo(BigDecimal.ZERO) <= 0) {
                throw new PaymentException("El pedido no tiene un monto válido para pago.");
            }

            if (request.getGrupoPagoUsuarioId() == null) {
                if (pedidoInfo.getUsuarioId() != null && !pedidoInfo.getUsuarioId().equals(usuarioId)) {
                    throw new PaymentException("El pedido no pertenece al usuario autenticado");
                }
                BigDecimal valorTotalOficial = calcularValorTotalOficial(pedidoInfo, request.getPedidoIds());
                if (request.getMonto() != null && request.getMonto().compareTo(valorTotalOficial) != 0) {
                    log.warn(
                            "[BU-03] Monto manipulado por el cliente en MP payWithToken ({}). Reemplazado por oficial: {}",
                            request.getMonto(), valorTotalOficial);
                }
                request.setMonto(valorTotalOficial);
            } else {
                if (grupoPagoUsuario == null) {
                    throw new PaymentException("La cuota de pago grupal especificada no existe.");
                }
                GrupoPago gp = grupoPagoUsuario.getGrupoPago();
                if (gp != null && gp.getPedidoId() != null
                        && !request.getPedidoId().equals(gp.getPedidoId())) {
                    boolean pedidoAsociado = grupoPagoPedidoRepository.existsByGrupoPagoIdAndPedidoId(gp.getId(),
                            request.getPedidoId());
                    if (!pedidoAsociado) {
                        throw new PaymentException("La cuota de pago grupal no corresponde al pedido indicado.");
                    }
                }
                if (grupoPagoUsuario.getUsuarioId() != null
                        && !grupoPagoUsuario.getUsuarioId().equals(0L)
                        && !grupoPagoUsuario.getUsuarioId().equals(usuarioId)) {
                    throw new PaymentException("La cuota de pago grupal no pertenece al usuario autenticado");
                }

                boolean esLibre = gp != null && "LIBRE_PAGO".equalsIgnoreCase(gp.getModalidadDivision());

                if (esLibre || grupoPagoUsuario.getMontoAsignado() == null) {
                    // Modalidad LIBRE APORTE: Respetar el monto que el usuario ingresó
                    if (request.getMonto() == null || request.getMonto().compareTo(BigDecimal.ZERO) <= 0) {
                        throw new PaymentException("Debe ingresar un monto válido a aportar.");
                    }
                    if (gp != null && gp.getSaldoPendiente() != null
                            && request.getMonto().compareTo(gp.getSaldoPendiente()) > 0) {
                        throw new PaymentException("El monto a aportar ($" + request.getMonto()
                                + ") supera el saldo pendiente del grupo ($" + gp.getSaldoPendiente() + ").");
                    }
                    // request.getMonto() se mantiene intacto sin ser alterado
                } else {
                    // Modalidad POR PARTES IGUALES: Cuota fija preasignada
                    BigDecimal asignado = grupoPagoUsuario.getMontoAsignado();
                    BigDecimal pagado = grupoPagoUsuario.getMontoPagado() != null
                            ? grupoPagoUsuario.getMontoPagado()
                            : BigDecimal.ZERO;
                    BigDecimal saldoCuota = asignado.subtract(pagado);
                    if (saldoCuota.compareTo(BigDecimal.ZERO) <= 0) {
                        if (gp != null && gp.getSaldoPendiente() != null
                                && gp.getSaldoPendiente().compareTo(BigDecimal.ZERO) > 0) {
                            saldoCuota = gp.getSaldoPendiente();
                        } else {
                            throw new PaymentException("La cuota de pago grupal ya se encuentra saldada.");
                        }
                    }
                    if (gp != null && gp.getSaldoPendiente() != null
                            && saldoCuota.compareTo(gp.getSaldoPendiente()) > 0) {
                        saldoCuota = gp.getSaldoPendiente();
                    }
                    request.setMonto(saldoCuota);
                }
            }
        }

        // 3. Crear registro PedidoPago local
        PedidoPago pedidoPago = PedidoPago.builder()
                .pedidoId(request.getPedidoId())
                .arenaId(arenaId)
                .usuarioId(usuarioId)
                .tipoPago(tipoPago)
                .grupoPagoUsuario(grupoPagoUsuario)
                .pasarelaId(PASARELA_MERCADOPAGO_ID)
                .monto(request.getMonto())
                .mpAccount(MercadoPagoAccount.STANDARD.name())
                .moneda(mercadoPagoProperties.getCurrency())
                .referenciaPago(referenciaPago)
                .ipCliente(ipCliente)
                .estadoId(1) // 1: Iniciado
                .creacionUsuario(usuarioId)
                .build();
        pedidoPago = pedidoPagoRepository.save(pedidoPago);

        // 4. Invocar cobro recurrente con ApiOrders (v1/orders)
        String totalAmountStr = request.getMonto().toPlainString();
        String description = request.getDescription() != null ? request.getDescription()
                : "Cobro One-Click Pedido #" + request.getPedidoId();

        MpOrderRequest.Item item = MpOrderRequest.Item.builder()
                .title(description)
                .description(description)
                .quantity(1)
                .unitPrice(totalAmountStr)
                .build();

        MpOrderRequest.Payment paymentItem = MpOrderRequest.Payment.builder()
                .amount(totalAmountStr)
                .automaticPayments(MpOrderRequest.AutomaticPayment.builder()
                        .paymentProfileId(paymentProfileId)
                        .build())
                .storedCredential(MpOrderRequest.StoredCredential.builder()
                        .paymentInitiator("merchant")
                        .reason("recurring")
                        .firstPayment(false)
                        .build())
                .build();

        MpOrderRequest orderReq = MpOrderRequest.builder()
                .type("online")
                .externalReference(referenciaPago)
                .processingMode("automatic")
                .captureMode("automatic")
                .totalAmount(totalAmountStr)
                .description(description)
                .payer(MpOrderRequest.Payer.builder()
                        .customerId(cliente.getMpCustomerId())
                        .build())
                .transactions(MpOrderRequest.Transactions.builder()
                        .payments(List.of(paymentItem))
                        .build())
                .items(List.of(item))
                .build();

        String idempotencyKey = UUID.randomUUID().toString();
        MpOrderResponse mpResp = mercadoPagoClient.createOrder(orderReq, arenaId, usuarioId, idempotencyKey);

        pedidoPago.setMpOrderId(mpResp.getId());
        var firstPayment = mpResp.getFirstPayment();
        if (firstPayment != null) {
            pedidoPago.setMpPaymentId(firstPayment.getId());
            String authCode = firstPayment.resolveAuthorizationCode();
            if (authCode != null && !authCode.isBlank()) {
                pedidoPago.setAuthCode(authCode);
            }
        } else if (mpResp.getId() != null && !mpResp.getId().isBlank()) {
            pedidoPago.setAuthCode(mpResp.getId());
        }

        String mpStatus = mpResp.getStatus();
        boolean isApproved = "processed".equalsIgnoreCase(mpStatus) || "approved".equalsIgnoreCase(mpStatus);

        String friendlyTokenRejection = isApproved ? null
                : translateMpRejectionDetail(mpResp.getStatusDetail(),
                        "No se pudo procesar el pago con tu tarjeta guardada. Intenta con otro medio de pago.");

        if (isApproved) {
            onPaymentApproved(pedidoPago, "Cobro One-Click procesado exitosamente por Mercado Pago",
                    pedidoPago.getAuthCode(), "MERCADOPAGO");
        } else {
            pedidoPago.setEstadoId(PedidoPago.ESTADO_RECHAZADO); // 24: Rechazado (Flujo 5)
            pedidoPago.setErrorMessage(friendlyTokenRejection);
            pedidoPagoRepository.save(pedidoPago);
        }

        return PaymentTokenResponse.builder()
                .pedidoPagoId(pedidoPago.getId())
                .pedidoId(pedidoPago.getPedidoId())
                .referenciaPago(referenciaPago)
                .credibancoOrderId(mpResp.getId())
                .estadoId(pedidoPago.getEstadoId())
                .estadoNombre(mapEstadoNombre(pedidoPago.getEstadoId()))
                .monto(pedidoPago.getMonto())
                .moneda(pedidoPago.getMoneda())
                .authCode(pedidoPago.getAuthCode())
                .actionCode(mpResp.getStatus())
                .mensaje(isApproved ? "Pago realizado exitosamente con tarjeta guardada"
                        : friendlyTokenRejection)
                .requiere3ds(false)
                .fechaPago(pedidoPago.getFechaPago())
                .build();
    }

    @Override
    @Transactional
    public RefundResponse refundOrder(RefundPaymentRequest request, String arenaId, Long usuarioId) {
        PedidoPago pedidoPago = pedidoPagoRepository.findById(request.getPedidoPagoId())
                .orElseThrow(() -> new ResourceNotFoundException("PedidoPago no encontrado"));

        boolean isApproved = Integer.valueOf(PedidoPago.ESTADO_APROBADO).equals(pedidoPago.getEstadoId())
                || Integer.valueOf(2).equals(pedidoPago.getEstadoId());
        if (!isApproved) {
            throw new PaymentException("Solo se pueden reembolsar pagos en estado Aprobado");
        }

        if (pedidoPago.getMpOrderId() == null) {
            throw new PaymentException("El pago no cuenta con un ID de orden de Mercado Pago para procesar reembolso");
        }

        BigDecimal montoReembolso = request.getMonto() != null ? request.getMonto() : pedidoPago.getMonto();
        mercadoPagoClient.refundOrder(pedidoPago.getMpOrderId(), pedidoPago.getMpPaymentId(), montoReembolso, arenaId,
                usuarioId, pedidoPago.resolveMpAccount());

        pedidoPago.setEstadoId(PedidoPago.ESTADO_REVERSADO); // 25: Reversado / Reembolsado (Flujo 5)
        pedidoPagoRepository.save(pedidoPago);

        orderingClient.updateOrderStatus(pedidoPago.getPedidoId(), PedidoPago.ESTADO_REVERSADO,
                "Reembolso procesado en Mercado Pago", null);

        return RefundResponse.builder()
                .pedidoPagoId(pedidoPago.getId())
                .credibancoOrderId(pedidoPago.getMpOrderId())
                .montoReembolsado(montoReembolso)
                .exito(true)
                .mensaje("Reembolso procesado exitosamente en Mercado Pago")
                .build();
    }

    @Override
    @Transactional
    public TarjetaGuardadaResponse tokenizeAndSaveCard(TokenizarTarjetaRequest request, String arenaId, Long usuarioId,
            String ipCliente) {
        UserClientResponse userInfo = authServiceClient.getUsuario(usuarioId).orElse(null);
        String payerEmail = userInfo != null && userInfo.getEmail() != null ? userInfo.getEmail()
                : "cliente_" + usuarioId + "@beathub.com";
        String payerName = userInfo != null && userInfo.getNombres() != null ? userInfo.getNombres() : "Cliente";
        String payerSurname = userInfo != null && userInfo.getApellidos() != null ? userInfo.getApellidos() : "BeatHub";

        ClientePago localCustomer = resolveOrCreateLocalCustomer(arenaId, usuarioId, payerEmail, payerName,
                payerSurname);

        // 1. Crear Card Token en Mercado Pago
        int expMonth = Integer.parseInt(request.getMesVencimiento().trim());
        int expYear = Integer.parseInt(request.getAnioVencimiento().trim());
        if (expYear < 100)
            expYear += 2000;

        MpCardTokenRequest tokenReq = MpCardTokenRequest.builder()
                .cardNumber(request.getPan().replaceAll("\\s+", ""))
                .expirationMonth(expMonth)
                .expirationYear(expYear)
                .securityCode(request.getCvc())
                .cardholder(MpCardTokenRequest.Cardholder.builder()
                        .name(request.getNombreTitular())
                        .build())
                .build();

        MpCardTokenResponse tokenResp = mercadoPagoClient.createCardToken(tokenReq, arenaId, usuarioId);

        // 2. Asociar tarjeta al Customer en Mercado Pago
        MpCustomerResponse.MpCardResponse mpCard = mercadoPagoClient.saveCustomerCard(localCustomer.getMpCustomerId(),
                tokenResp.getId(), arenaId, usuarioId);

        // 3. Crear Perfil de Pago recurrente
        String paymentMethodId = mpCard.getPaymentMethod() != null ? mpCard.getPaymentMethod().getId() : "visa";
        String profileId = createPaymentProfile(localCustomer.getMpCustomerId(), mpCard.getId(), paymentMethodId,
                arenaId, usuarioId);

        // 4. Guardar tarjeta en base de datos local
        String maskedCard = "************" + mpCard.getLastFourDigits();
        TarjetaClientePago tarjetaLocal = TarjetaClientePago.builder()
                .clientePago(localCustomer)
                .tarjetaId(mpCard.getId())
                .mpCardId(mpCard.getId())
                .mpPaymentProfileId(profileId)
                .paymentMethodId(paymentMethodId)
                .pasarelaId(PASARELA_MERCADOPAGO_ID)
                .tarjetaEnmascarada(maskedCard)
                .franquicia(paymentMethodId.toUpperCase())
                .expiracion(mpCard.getExpirationMonth() + "/" + mpCard.getExpirationYear())
                .titular(request.getNombreTitular())
                .alias(request.getAlias() != null ? request.getAlias()
                        : (paymentMethodId.toUpperCase() + " " + mpCard.getLastFourDigits()))
                .esPredeterminada(true)
                .estadoId(1)
                .creacionUsuario(usuarioId)
                .build();

        tarjetaLocal = tarjetaClientePagoRepository.save(tarjetaLocal);

        return TarjetaGuardadaResponse.builder()
                .id(tarjetaLocal.getId())
                .clientePagoId(localCustomer.getId())
                .bindingId(tarjetaLocal.getMpCardId())
                .tarjetaEnmascarada(maskedCard)
                .franquicia(tarjetaLocal.getFranquicia())
                .expiracion(tarjetaLocal.getExpiracion())
                .titular(tarjetaLocal.getTitular())
                .alias(tarjetaLocal.getAlias())
                .esPredeterminada(true)
                .estadoId(1)
                .creacionFecha(tarjetaLocal.getCreacionFecha())
                .mensaje("Tarjeta vinculada exitosamente con Mercado Pago")
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public List<TarjetaGuardadaResponse> getUserCards(String arenaId, Long usuarioId) {
        List<TarjetaClientePago> tarjetas = (arenaId != null && !arenaId.isBlank())
                ? tarjetaClientePagoRepository.findByClientePagoArenaIdAndClientePagoArenaUsuarioIdAndEstadoId(arenaId,
                        usuarioId, 1)
                : tarjetaClientePagoRepository.findByClientePagoArenaUsuarioIdAndEstadoId(usuarioId, 1);

        return tarjetas.stream()
                .map(t -> TarjetaGuardadaResponse.builder()
                        .id(t.getId())
                        .clientePagoId(t.getClientePago() != null ? t.getClientePago().getId() : null)
                        .bindingId(t.getMpCardId() != null ? t.getMpCardId()
                                : (t.getTarjetaId() != null ? t.getTarjetaId() : t.getClientePago().getBindingId()))
                        .tarjetaEnmascarada(t.getTarjetaEnmascarada())
                        .franquicia(t.getFranquicia())
                        .expiracion(t.getExpiracion())
                        .titular(t.getTitular())
                        .alias(t.getAlias())
                        .esPredeterminada(Boolean.TRUE.equals(t.getEsPredeterminada()))
                        .estadoId(t.getEstadoId())
                        .creacionFecha(t.getCreacionFecha())
                        .build())
                .toList();
    }

    @Override
    @Transactional
    public void deleteUserCard(Long tarjetaId, String arenaId, Long usuarioId) {
        TarjetaClientePago tarjeta = (arenaId != null && !arenaId.isBlank())
                ? tarjetaClientePagoRepository
                        .findByIdAndClientePagoArenaIdAndClientePagoArenaUsuarioId(tarjetaId, arenaId, usuarioId)
                        .orElse(null)
                : tarjetaClientePagoRepository.findByIdAndClientePagoArenaUsuarioId(tarjetaId, usuarioId).orElse(null);

        if (tarjeta == null) {
            throw new ResourceNotFoundException("Tarjeta con ID " + tarjetaId + " no encontrada");
        }

        tarjeta.setEstadoId(2); // Desactivada
        tarjetaClientePagoRepository.save(tarjeta);

        if (tarjeta.getMpCardId() != null && tarjeta.getClientePago() != null
                && tarjeta.getClientePago().getMpCustomerId() != null) {
            try {
                mercadoPagoClient.deleteCustomerCard(tarjeta.getClientePago().getMpCustomerId(), tarjeta.getMpCardId(),
                        arenaId, usuarioId);
            } catch (Exception ex) {
                log.warn("No se pudo desvincular tarjeta en Mercado Pago: {}", ex.getMessage());
            }
        }
    }

    @Override
    @Transactional
    public void processWebhook(String rawBody, String xSignature, String xRequestId, String dataId) {
        log.info("[MercadoPago Webhook] Recibido payload: {}, xSignature={}, xRequestId={}, dataId={}",
                rawBody, xSignature, xRequestId, dataId);

        // 1. Validar firma HMAC SHA-256 obligatoria (Fail-Closed: C-01) soportando
        // cuenta Estándar y Davivienda
        String stdSecret = mercadoPagoProperties.getWebhookSecret();
        String daviSecret = mercadoPagoProperties.resolveWebhookSecret(MercadoPagoAccount.DAVIVIENDA_10);
        boolean hasStdSecret = stdSecret != null && !stdSecret.isBlank();
        boolean hasDaviSecret = daviSecret != null && !daviSecret.isBlank();

        if (!hasStdSecret && !hasDaviSecret) {
            log.error(
                    "[MercadoPago Webhook] Webhook secret no configurado en ninguna cuenta; rechazando notificación por seguridad (Fail-Closed)");
            throw new UnauthorizedException("Webhook secret de Mercado Pago no configurado");
        }
        if (xSignature == null || xSignature.isBlank() || xRequestId == null || xRequestId.isBlank()) {
            log.error("[MercadoPago Webhook] Headers de firma ausentes (x-signature={}, x-request-id={})",
                    xSignature, xRequestId);
            throw new UnauthorizedException("Headers de autenticación x-signature y x-request-id son obligatorios");
        }

        boolean valid = false;
        RuntimeException lastEx = null;
        if (hasStdSecret) {
            try {
                validateWebhookSignature(stdSecret, rawBody, xSignature, xRequestId, dataId);
                valid = true;
            } catch (UnauthorizedException | PaymentException ex) {
                lastEx = ex;
            }
        }
        if (!valid && hasDaviSecret) {
            try {
                validateWebhookSignature(daviSecret, rawBody, xSignature, xRequestId, dataId);
                valid = true;
            } catch (UnauthorizedException | PaymentException ex) {
                lastEx = ex;
            }
        }
        if (!valid) {
            if (lastEx instanceof UnauthorizedException uex) {
                throw uex;
            }
            throw new UnauthorizedException(lastEx != null ? lastEx.getMessage()
                    : "Firma del webhook inválida para todas las cuentas configuradas");
        }

        // 2. Extraer ID de la orden o pago
        String orderId = dataId;
        String topic = null;
        try {
            if (rawBody != null && !rawBody.isBlank()) {
                JsonNode root = objectMapper.readTree(rawBody);
                if (root.has("topic")) {
                    topic = root.get("topic").asText();
                } else if (root.has("type")) {
                    topic = root.get("type").asText();
                }

                if (orderId == null || orderId.isBlank()) {
                    if (root.has("data") && root.get("data").has("id")) {
                        orderId = root.get("data").get("id").asText();
                    } else if (root.has("resource")) {
                        String res = root.get("resource").asText();
                        orderId = res.contains("/") ? res.substring(res.lastIndexOf('/') + 1) : res;
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("[MercadoPago Webhook] Error parseando JSON de notificaciÃƒÂ³n: {}", ex.getMessage());
        }

        if (orderId == null || orderId.isBlank()) {
            log.warn("[MercadoPago Webhook] NotificaciÃƒÂ³n sin identificador de orden o recurso vÃƒÂ¡lido");
            return;
        }

        // 3. Buscar PedidoPago asociado por mpOrderId, referencia o id
        final String lookupOrderId = orderId;
        PedidoPago pedidoPago = pedidoPagoRepository.findByMpOrderId(lookupOrderId)
                .or(() -> pedidoPagoRepository.findByReferenciaPago(lookupOrderId))
                .or(() -> pedidoPagoRepository.findByMpPaymentId(lookupOrderId))
                .orElse(null);

        if (pedidoPago != null) {
            log.info("[MercadoPago Webhook] Reconciliando pedido pago #{} (Estado actual: {}) para orden/pago MP {}",
                    pedidoPago.getId(), pedidoPago.getEstadoId(), orderId);
            if (orderId.matches("\\d+")
                    && (pedidoPago.getMpPaymentId() == null || !isApprovedEstado(pedidoPago.getEstadoId()))) {
                pedidoPago.setMpPaymentId(orderId);
                pedidoPagoRepository.save(pedidoPago);
            }
            syncAndMapOrderStatus(pedidoPago, pedidoPago.getArenaId(), pedidoPago.getUsuarioId(), true);
        } else {
            // A. Si el evento es un pago o el ID es puramente numérico, consultar
            // getPayment
            boolean isPaymentTopic = (topic != null && (topic.contains("payment") || topic.contains("pago")))
                    || orderId.matches("\\d+");
            if (isPaymentTopic) {
                try {
                    com.beathub.multiarenas.delivery.payment.client.dto.mercadopago.MpPaymentDetailResponse mpPayment = null;
                    try {
                        mpPayment = mercadoPagoClient.getPayment(orderId, null, null, MercadoPagoAccount.STANDARD);
                    } catch (Exception exStd) {
                        if (mercadoPagoProperties.getDavivienda().isConfigured()) {
                            mpPayment = mercadoPagoClient.getPayment(orderId, null, null,
                                    MercadoPagoAccount.DAVIVIENDA_10);
                        } else {
                            throw exStd;
                        }
                    }
                    if (mpPayment != null && mpPayment.getExternalReference() != null) {
                        PedidoPago porRef = pedidoPagoRepository.findByReferenciaPago(mpPayment.getExternalReference())
                                .orElse(null);
                        if (porRef != null) {
                            log.info(
                                    "[MercadoPago Webhook] PedidoPago #{} localizado por external_reference de pago: {} (paymentId={}, status={})",
                                    porRef.getId(), mpPayment.getExternalReference(), orderId, mpPayment.getStatus());
                            if (porRef.getMpPaymentId() == null || !isApprovedEstado(porRef.getEstadoId())) {
                                porRef.setMpPaymentId(orderId);
                                pedidoPagoRepository.save(porRef);
                            }
                            int webhookEstadoId = mapMpStatusToEstadoId(mpPayment.getStatus(),
                                    mpPayment.getStatusDetail());
                            if (!isApprovedEstado(porRef.getEstadoId())
                                    && webhookEstadoId == PedidoPago.ESTADO_APROBADO) {
                                // Aplicar directamente la aprobación ya confirmada por getPayment sin
                                // arriesgar que v1/orders o /v1/payments/search devuelvan un intento previo
                                // rechazado
                                porRef.setMpPaymentId(orderId);
                                porRef.setActionCode(mpPayment.getStatus());
                                porRef.setActionCodeDescription(mpPayment.getStatusDetail());
                                String authCode = mpPayment.resolveAuthorizationCode();
                                if (authCode != null && !authCode.isBlank()) {
                                    porRef.setAuthCode(authCode);
                                }
                                validatePaymentIntegrity(porRef, mpPayment.getTransactionAmount(),
                                        mpPayment.getCurrencyId(), mpPayment.getExternalReference(),
                                        "webhook/v1/payments:" + orderId);
                                syncRoundedMontoIfZeroDecimal(porRef, mpPayment.getTransactionAmount(),
                                        mpPayment.getCurrencyId());
                                applyStateTransition(porRef, PedidoPago.ESTADO_APROBADO, mpPayment.getStatus(),
                                        mpPayment.getStatusDetail(), mpPayment.resolveFriendlyPaymentName());
                            } else {
                                syncAndMapOrderStatus(porRef, porRef.getArenaId(), porRef.getUsuarioId(), true);
                            }
                            return;
                        }
                    }
                } catch (Exception ex) {
                    log.warn("[MercadoPago Webhook] No se pudo resolver por payment {}: {}", orderId, ex.getMessage());
                }
            }

            // B. Intentar consultar orden directamente ante MP para obtener
            // external_reference
            try {
                MpOrderResponse mpOrder = null;
                try {
                    mpOrder = mercadoPagoClient.getOrder(orderId, null, null, MercadoPagoAccount.STANDARD);
                } catch (Exception exStd) {
                    if (mercadoPagoProperties.getDavivienda().isConfigured()) {
                        mpOrder = mercadoPagoClient.getOrder(orderId, null, null, MercadoPagoAccount.DAVIVIENDA_10);
                    } else {
                        throw exStd;
                    }
                }
                if (mpOrder != null && mpOrder.getExternalReference() != null) {
                    PedidoPago porRef = pedidoPagoRepository.findByReferenciaPago(mpOrder.getExternalReference())
                            .orElse(null);
                    if (porRef != null) {
                        log.info(
                                "[MercadoPago Webhook] PedidoPago #{} localizado por external_reference de orden: {}",
                                porRef.getId(), mpOrder.getExternalReference());
                        if (porRef.getMpOrderId() == null) {
                            porRef.setMpOrderId(orderId);
                            pedidoPagoRepository.save(porRef);
                        }
                        syncAndMapOrderStatus(porRef, porRef.getArenaId(), porRef.getUsuarioId(), true);
                    }
                }
            } catch (Exception ex) {
                log.warn("[MercadoPago Webhook] Transacción {} no localizada localmente: {}", orderId,
                        ex.getMessage());
            }
        }
    }

    private void validateWebhookSignature(String secret, String rawBody, String xSignature, String xRequestId,
            String dataId) {
        try {
            Map<String, String> parts = new HashMap<>();
            for (String pair : xSignature.split(",")) {
                String[] kv = pair.split("=", 2);
                if (kv.length == 2) {
                    parts.put(kv[0].trim(), kv[1].trim());
                }
            }

            String ts = parts.get("ts");
            String receivedSignature = parts.get("v1");
            if (ts == null || receivedSignature == null) {
                log.error("[MercadoPago Webhook] x-signature inválido o incompleto");
                throw new UnauthorizedException("Header x-signature incompleto o inválido en webhook");
            }

            // Ventana anti-replay de 5 minutos
            try {
                long tsSeconds = Long.parseLong(ts);
                long nowSeconds = System.currentTimeMillis() / 1000;
                if (Math.abs(nowSeconds - tsSeconds) > 300) {
                    log.error("[MercadoPago Webhook] Timestamp x-signature desfasado (ts: {}, actual: {})", ts,
                            nowSeconds);
                    throw new UnauthorizedException("Timestamp x-signature fuera de la ventana de validez permitida");
                }
            } catch (NumberFormatException nfe) {
                log.error("[MercadoPago Webhook] Timestamp inválido en x-signature: {}", ts);
                throw new UnauthorizedException("Timestamp numérico requerido en x-signature");
            }

            String resolvedId = dataId != null ? dataId : "";
            if (resolvedId.isBlank() && rawBody != null) {
                JsonNode root = objectMapper.readTree(rawBody);
                if (root.has("data") && root.get("data").has("id")) {
                    resolvedId = root.get("data").get("id").asText();
                }
            }

            String manifest = "id:" + resolvedId.toLowerCase() + ";request-id:" + xRequestId + ";ts:" + ts + ";";
            boolean valid = hmacSignatureService.verifySignature(secret, manifest, receivedSignature);
            if (!valid) {
                log.error("[MercadoPago Webhook] Firma HMAC SHA256 no coincidió con el secreto");
                throw new UnauthorizedException("Firma HMAC SHA-256 no coincide con el webhook recibido");
            } else {
                log.info("[MercadoPago Webhook] Firma HMAC SHA256 verificada exitosamente");
            }
        } catch (UnauthorizedException ue) {
            throw ue;
        } catch (Exception ex) {
            log.error("[MercadoPago Webhook] Excepción verificando firma de webhook: {}", ex.getMessage());
            throw new UnauthorizedException("Error validando firma HMAC del webhook: " + ex.getMessage());
        }
    }

    /**
     * C-01: Verifica integridad del pago reportado por Mercado Pago antes de
     * aprobar el PedidoPago local.
     * Valida relación pago-pedido (external_reference), monto cobrado (>= monto
     * esperado) y moneda.
     */
    private void validatePaymentIntegrity(PedidoPago pedidoPago, BigDecimal mpAmount, String mpCurrency,
            String mpExternalRef, String source) {
        if (mpExternalRef != null && !mpExternalRef.isBlank()
                && pedidoPago.getReferenciaPago() != null && !pedidoPago.getReferenciaPago().isBlank()
                && !mpExternalRef.trim().equals(pedidoPago.getReferenciaPago().trim())) {
            log.error(
                    "[C-01][MercadoPago] Referencia externa no coincide para PedidoPago #{}: esperada={}, recibida={}, source={}",
                    pedidoPago.getId(), pedidoPago.getReferenciaPago(), mpExternalRef, source);
            throw new PaymentException("La referencia externa del pago no corresponde al pedido");
        }

        if (mpAmount != null && pedidoPago.getMonto() != null) {
            String effectiveCurrency = (mpCurrency != null && !mpCurrency.isBlank()) ? mpCurrency
                    : pedidoPago.getMoneda();
            boolean noDecimals = effectiveCurrency == null || "COP".equalsIgnoreCase(effectiveCurrency.trim())
                    || "CLP".equalsIgnoreCase(effectiveCurrency.trim());
            BigDecimal expectedAmount = noDecimals
                    ? pedidoPago.getMonto().setScale(0, RoundingMode.HALF_UP)
                    : pedidoPago.getMonto();
            if (mpAmount.compareTo(expectedAmount) < 0) {
                log.error(
                        "[C-01][MercadoPago] Monto insuficiente para PedidoPago #{}: esperado={}, pagado={}, source={}",
                        pedidoPago.getId(), pedidoPago.getMonto(), mpAmount, source);
                throw new PaymentException("El monto pagado en Mercado Pago es inferior al monto del pedido");
            }
        }

        if (mpCurrency != null && !mpCurrency.isBlank()
                && pedidoPago.getMoneda() != null && !pedidoPago.getMoneda().isBlank()
                && !mpCurrency.trim().equalsIgnoreCase(pedidoPago.getMoneda().trim())) {
            log.error("[C-01][MercadoPago] Moneda no coincide para PedidoPago #{}: esperada={}, recibida={}, source={}",
                    pedidoPago.getId(), pedidoPago.getMoneda(), mpCurrency, source);
            throw new PaymentException("La moneda del pago en Mercado Pago no coincide con la del pedido");
        }
    }

    private void syncRoundedMontoIfZeroDecimal(PedidoPago pedidoPago, BigDecimal mpAmount, String mpCurrency) {
        if (pedidoPago == null || mpAmount == null || pedidoPago.getMonto() == null) {
            return;
        }
        String effectiveCurrency = (mpCurrency != null && !mpCurrency.isBlank()) ? mpCurrency : pedidoPago.getMoneda();
        boolean noDecimals = effectiveCurrency == null || "COP".equalsIgnoreCase(effectiveCurrency.trim())
                || "CLP".equalsIgnoreCase(effectiveCurrency.trim());
        if (noDecimals && mpAmount.compareTo(pedidoPago.getMonto()) < 0
                && mpAmount.compareTo(pedidoPago.getMonto().setScale(0, RoundingMode.HALF_UP)) >= 0) {
            pedidoPago.setMonto(mpAmount);
        }
    }

    private ClientePago resolveOrCreateLocalCustomer(String arenaId, Long usuarioId, String email, String nombre,
            String apellido) {
        ClientePago local = clientePagoRepository.findFirstByArenaIdAndArenaUsuarioId(arenaId, usuarioId)
                .or(() -> clientePagoRepository.findFirstByArenaUsuarioId(usuarioId))
                .orElse(null);

        if (local != null && local.getMpCustomerId() != null && !local.getMpCustomerId().isBlank()) {
            return local;
        }

        // Buscar en MP por email
        MpCustomerResponse mpCust = mercadoPagoClient.searchCustomer(email, arenaId, usuarioId);
        if (mpCust == null) {
            mpCust = mercadoPagoClient.createCustomer(MpCustomerRequest.builder()
                    .email(email)
                    .firstName(nombre)
                    .lastName(apellido)
                    .build(), arenaId, usuarioId);
        }

        if (local == null) {
            local = ClientePago.builder()
                    .clienteReferencia("CUST-" + usuarioId)
                    .arenaUsuarioId(usuarioId)
                    .arenaId(arenaId)
                    .mpCustomerId(mpCust.getId())
                    .estadoId(1)
                    .creacionUsuario(usuarioId)
                    .build();
        } else {
            local.setMpCustomerId(mpCust.getId());
        }

        return clientePagoRepository.save(local);
    }

    private String getOrCreatePaymentProfile(String customerId, TarjetaClientePago localCard, String arenaId,
            Long usuarioId) {
        List<MpPaymentProfileResponse> profiles = mercadoPagoClient.getPaymentProfiles(customerId, arenaId, usuarioId);
        for (MpPaymentProfileResponse p : profiles) {
            if (p.getPaymentMethods() != null) {
                for (var pm : p.getPaymentMethods()) {
                    if (pm.getCardId() != null && pm.getCardId().equals(localCard.getMpCardId())) {
                        return p.getId();
                    }
                }
            }
        }

        return createPaymentProfile(customerId, localCard.getMpCardId(), localCard.getPaymentMethodId(), arenaId,
                usuarioId);
    }

    private String createPaymentProfile(String customerId, String cardId, String paymentMethodId, String arenaId,
            Long usuarioId) {
        String pmId = paymentMethodId != null ? paymentMethodId.toLowerCase() : "visa";
        if (pmId.startsWith("deb"))
            pmId = pmId.substring(3);

        MpPaymentProfileRequest req = MpPaymentProfileRequest.builder()
                .description("Perfil Recurrente BeatHub Delivery")
                .paymentMethods(List.of(MpPaymentProfileRequest.ProfilePaymentMethod.builder()
                        .id(pmId)
                        .type("credit_card")
                        .cardId(cardId)
                        .defaultMethod(true)
                        .build()))
                .build();

        MpPaymentProfileResponse resp = mercadoPagoClient.createPaymentProfile(customerId, req, arenaId, usuarioId);
        return resp.getId();
    }

    private int mapMpStatusToEstadoId(String status, String statusDetail) {
        if (status == null) {
            return PedidoPago.ESTADO_INICIADO;
        }
        String s = status.trim().toLowerCase();
        String d = statusDetail != null ? statusDetail.trim().toLowerCase() : "";

        if ("refunded".equals(s) || "charged_back".equals(s) || "partially_refunded".equals(d)) {
            return PedidoPago.ESTADO_REVERSADO; // 25: Reversado / Reembolsado (Flujo 5)
        }
        if ("approved".equals(s) || "processed".equals(s) || "accredited".equals(s) || "accredited".equals(d)
                || ("closed".equals(s) && (d.contains("approved") || d.contains("accredited") || d.contains("paid")))) {
            return PedidoPago.ESTADO_APROBADO; // 23: Aprobado (Flujo 5)
        }
        if ("rejected".equals(s) || "failed".equals(s)) {
            return PedidoPago.ESTADO_RECHAZADO; // 24: Rechazado (Flujo 5)
        }
        if ("cancelled".equals(s)) {
            return PedidoPago.ESTADO_ANULADO; // 26: Anulado (Flujo 5)
        }
        if ("pending".equals(s) || "in_process".equals(s) || "in_mediation".equals(s) || "authorized".equals(s)) {
            return PedidoPago.ESTADO_INICIADO; // 22: Iniciado / Pendiente (Flujo 5)
        }
        return PedidoPago.ESTADO_INICIADO;
    }

    private boolean isStateChangeAllowed(Integer currentEstadoId, int newEstadoId, String rawStatus) {
        if (currentEstadoId == null) {
            return true;
        }
        if (currentEstadoId == newEstadoId) {
            return true;
        }
        // Inmutabilidad de Pagado / Aprobado (23 en Flujo 5 o 2 histórico):
        boolean isApproved = Integer.valueOf(PedidoPago.ESTADO_APROBADO).equals(currentEstadoId)
                || Integer.valueOf(2).equals(currentEstadoId);
        if (isApproved) {
            if (newEstadoId == PedidoPago.ESTADO_REVERSADO || newEstadoId == 25 || newEstadoId == 4) {
                return true;
            }
            log.info(
                    "🛡️ [MercadoPago] Ignorando cambio de estado regresivo para transacción APROBADA: estado actual={} -> nuevo intentado={} ({})",
                    currentEstadoId, newEstadoId, rawStatus);
            return false;
        }
        // Transacciones ya Reversadas / Reembolsadas (25 en Flujo 5 o 4 histórico):
        // estado terminal
        boolean isRefunded = Integer.valueOf(PedidoPago.ESTADO_REVERSADO).equals(currentEstadoId)
                || Integer.valueOf(25).equals(currentEstadoId)
                || Integer.valueOf(4).equals(currentEstadoId);
        if (isRefunded) {
            log.info(
                    "🛡️ [MercadoPago] Ignorando cambio de estado para transacción ya REVERSADA/REEMBOLSADA: estado actual={} -> nuevo intentado={} ({})",
                    currentEstadoId, newEstadoId, rawStatus);
            return false;
        }
        return true;
    }

    private void applyStateTransition(PedidoPago pedidoPago, int newEstadoId, String rawStatus, String statusDetail,
            String resolvedMedioPago) {
        applyStateTransition(pedidoPago, newEstadoId, rawStatus, statusDetail, resolvedMedioPago, "MERCADOPAGO");
    }

    private void applyStateTransition(PedidoPago pedidoPago, int newEstadoId, String rawStatus, String statusDetail,
            String resolvedMedioPago, String terminalCode) {
        Integer currentEstadoId = pedidoPago.getEstadoId();

        if (!isStateChangeAllowed(currentEstadoId, newEstadoId, rawStatus)) {
            // Guardar solo metadatos si no existían (authCode, actionCode, etc.) sin
            // alterar el estado
            pedidoPagoRepository.save(pedidoPago);
            return;
        }

        boolean stateChanged = !Integer.valueOf(newEstadoId).equals(currentEstadoId);
        String effectiveTerminal = (terminalCode != null && !terminalCode.isBlank()) ? terminalCode : "MERCADOPAGO";
        if (newEstadoId == PedidoPago.ESTADO_APROBADO || newEstadoId == 2) {
            onPaymentApproved(pedidoPago, "Pago aprobado por Mercado Pago", pedidoPago.getAuthCode(),
                    effectiveTerminal, resolvedMedioPago);
        } else if (newEstadoId == PedidoPago.ESTADO_REVERSADO || newEstadoId == 4) {
            String friendlyMsg = translateMpRejectionDetail(statusDetail, "Reembolso procesado en Mercado Pago");
            pedidoPago.setEstadoId(PedidoPago.ESTADO_REVERSADO);
            pedidoPago.setErrorMessage(friendlyMsg);
            pedidoPagoRepository.save(pedidoPago);
            if (stateChanged) {
                try {
                    orderingClient.updateOrderStatus(pedidoPago.getPedidoId(), PedidoPago.ESTADO_REVERSADO,
                            "Pedido reembolsado/reversado en Mercado Pago", null);
                } catch (Exception ex) {
                    log.warn("No se pudo notificar reembolso a Ordering para pedido #{}: {}", pedidoPago.getPedidoId(),
                            ex.getMessage());
                }
                notificarCambioEstado(pedidoPago, PedidoPago.ESTADO_REVERSADO, "Pago Reembolsado", friendlyMsg);
            }
        } else if (newEstadoId == PedidoPago.ESTADO_RECHAZADO || newEstadoId == 3) {
            String friendlyMsg = translateMpRejectionDetail(statusDetail,
                    "Tu entidad bancaria rechazó el pago. Intenta nuevamente con otra tarjeta o medio de pago.");
            pedidoPago.setEstadoId(PedidoPago.ESTADO_RECHAZADO);
            pedidoPago.setErrorMessage(friendlyMsg);
            pedidoPagoRepository.save(pedidoPago);
            if (stateChanged) {
                notificarCambioEstado(pedidoPago, PedidoPago.ESTADO_RECHAZADO, "Pago Rechazado", friendlyMsg);
            }
        } else if (newEstadoId == PedidoPago.ESTADO_ANULADO || newEstadoId == 5) {
            String friendlyMsg = translateMpRejectionDetail(statusDetail,
                    "La transacción fue cancelada o expiró antes de completarse.");
            pedidoPago.setEstadoId(PedidoPago.ESTADO_ANULADO);
            pedidoPago.setErrorMessage(friendlyMsg);
            pedidoPagoRepository.save(pedidoPago);
            if (stateChanged) {
                notificarCambioEstado(pedidoPago, PedidoPago.ESTADO_ANULADO, "Pago Cancelado", friendlyMsg);
            }
        } else {
            // PedidoPago.ESTADO_INICIADO (22)
            pedidoPago.setEstadoId(PedidoPago.ESTADO_INICIADO);
            pedidoPagoRepository.save(pedidoPago);
        }
    }

    static String translateMpRejectionDetail(String statusDetail, String fallback) {
        if (statusDetail == null || statusDetail.isBlank()) {
            return fallback;
        }
        String code = statusDetail.trim().toLowerCase(Locale.ROOT);
        return switch (code) {
            case "cc_rejected_other_reason" ->
                "Tu entidad bancaria rechazó el pago. Intenta con otra tarjeta o medio de pago.";
            case "cc_rejected_insufficient_amount" ->
                "Fondos insuficientes en la tarjeta. Intenta con otro medio de pago.";
            case "cc_rejected_bad_filled_security_code" ->
                "Código de seguridad (CVV) incorrecto. Verifica los datos de tu tarjeta.";
            case "cc_rejected_bad_filled_date" ->
                "Fecha de vencimiento de la tarjeta incorrecta. Verifica e intenta de nuevo.";
            case "cc_rejected_bad_filled_card_number" ->
                "Número de tarjeta incorrecto. Verifica e intenta nuevamente.";
            case "cc_rejected_bad_filled_other" ->
                "Revisa los datos de tu tarjeta e intenta nuevamente.";
            case "cc_rejected_call_for_authorize" ->
                "Debes autorizar este pago con tu banco o intentar con otra tarjeta.";
            case "cc_rejected_card_disabled" ->
                "Tu tarjeta no está habilitada para pagos en línea. Contacta a tu banco o usa otra tarjeta.";
            case "cc_rejected_card_error" ->
                "No pudimos procesar tu tarjeta. Intenta nuevamente o usa otro medio de pago.";
            case "cc_rejected_duplicated_payment" ->
                "Ya se registró un pago reciente por este monto. Espera unos minutos o usa otra tarjeta.";
            case "cc_rejected_high_risk", "high_risk", "rejected_high_risk", "rejected_by_regulations",
                    "rejected_by_bank", "cc_rejected_blacklist" ->
                "El pago fue rechazado por validación de seguridad. Intenta con otro medio de pago.";
            case "cc_rejected_invalid_installments" ->
                "Tu tarjeta no admite la cantidad de cuotas seleccionada.";
            case "cc_rejected_max_attempts" ->
                "Superaste el límite de intentos permitidos con esta tarjeta. Usa otro medio de pago.";
            case "cc_rejected_3ds_mandatory", "cc_rejected_3ds_challenge" ->
                "Tu banco requiere verificación adicional (3DS) para autorizar el pago.";
            case "expired", "by_collector", "by_payer", "cancelled", "canceled" ->
                "La transacción fue cancelada o expiró antes de completarse.";
            default -> {
                if (code.startsWith("cc_rejected_") || code.startsWith("rejected_") || code.matches("^[a-z0-9_]+$")) {
                    yield fallback;
                }
                yield statusDetail.trim();
            }
        };
    }

    private void onPaymentApproved(PedidoPago pedidoPago, String detailMessage, String autorizacion, String terminal) {
        onPaymentApproved(pedidoPago, detailMessage, autorizacion, terminal, "Tarjeta de crédito o débito");
    }

    private void onPaymentApproved(PedidoPago pedidoPago, String detailMessage, String autorizacion, String terminal,
            String friendlyPaymentMethod) {
        boolean alreadyApproved = Integer.valueOf(PedidoPago.ESTADO_APROBADO).equals(pedidoPago.getEstadoId())
                || Integer.valueOf(2).equals(pedidoPago.getEstadoId());
        if (alreadyApproved) {
            return;
        }

        pedidoPago.setEstadoId(PedidoPago.ESTADO_APROBADO); // 23: Aprobado (Flujo 5)
        pedidoPago.setFechaPago(LocalDateTime.now());
        if (autorizacion != null && !autorizacion.isBlank()) {
            pedidoPago.setAuthCode(autorizacion);
        }
        pedidoPagoRepository.save(pedidoPago);

        String effectiveAuth = (autorizacion != null && !autorizacion.isBlank())
                ? autorizacion
                : pedidoPago.getAuthCode();
        if (effectiveAuth == null || effectiveAuth.isBlank()) {
            effectiveAuth = pedidoPago.getMpPaymentId();
        }
        if (effectiveAuth == null || effectiveAuth.isBlank()) {
            effectiveAuth = pedidoPago.getMpOrderId();
        }

        String effectivePaymentMethod = (friendlyPaymentMethod != null && !friendlyPaymentMethod.isBlank())
                ? friendlyPaymentMethod
                : "Tarjeta de crédito o débito";

        if (pedidoPago.getGrupoPagoUsuario() != null) {
            GrupoPagoUsuario gpu = pedidoPago.getGrupoPagoUsuario();
            BigDecimal pagadoPrevio = gpu.getMontoPagado() != null ? gpu.getMontoPagado() : BigDecimal.ZERO;
            gpu.setMontoPagado(pagadoPrevio.add(pedidoPago.getMonto()));
            BigDecimal TOLERANCIA_REDONDEO_CUOTA = new BigDecimal("1.00");
            if (gpu.getMontoAsignado() != null
                    && gpu.getMontoAsignado().subtract(gpu.getMontoPagado())
                            .compareTo(TOLERANCIA_REDONDEO_CUOTA) <= 0) {
                gpu.setEstadoId(2);
            }
            grupoPagoUsuarioRepository.save(gpu);

            GrupoPago gp = gpu.getGrupoPago();
            if (gp != null) {
                BigDecimal totalPagadoPrevio = gp.getTotalPagado() != null ? gp.getTotalPagado() : BigDecimal.ZERO;
                BigDecimal nuevoTotalPagado = totalPagadoPrevio.add(pedidoPago.getMonto());
                gp.setTotalPagado(nuevoTotalPagado);

                BigDecimal valorTotal = gp.getValorTotal() != null ? gp.getValorTotal() : BigDecimal.ZERO;
                BigDecimal nuevoSaldo = valorTotal.subtract(nuevoTotalPagado).max(BigDecimal.ZERO);

                // Tolerancia para centavos o pesos residuales por redondeo de cuotas (COP, máximo 8 personas -> 4 COP)
                int personasGrupo = gp.getCantidadPersonas() != null && gp.getCantidadPersonas() > 1
                        ? Math.min(8, gp.getCantidadPersonas())
                        : 2;
                BigDecimal TOLERANCIA_REDONDEO = BigDecimal.valueOf(Math.min(4, Math.max(1, (personasGrupo + 1) / 2)));
                if (nuevoSaldo.compareTo(TOLERANCIA_REDONDEO) <= 0) {
                    nuevoSaldo = BigDecimal.ZERO;
                }
                gp.setSaldoPendiente(nuevoSaldo);

                if (nuevoSaldo.compareTo(BigDecimal.ZERO) <= 0) {
                    gp.setEstadoId(2);
                    String msg = "Pago grupal 100% completado con Mercado Pago (" + detailMessage + ")";
                    String authCodeFinal = gp.getCodigoUnico() != null ? gp.getCodigoUnico() : effectiveAuth;
                    orderingClient.updateOrderStatus(pedidoPago.getPedidoId(), PedidoPago.ESTADO_APROBADO, msg, null,
                            authCodeFinal, terminal,
                            gp.getValorTotal(), effectivePaymentMethod);
                    if (notificationServiceClient != null) {
                        try {
                            notificationServiceClient.notificarVacaCompletada(
                                    gp.getArenaId() != null && gp.getArenaId().matches("\\d+")
                                            ? Long.parseLong(gp.getArenaId())
                                            : 1L,
                                    pedidoPago.getUsuarioId() != null ? pedidoPago.getUsuarioId() : gpu.getUsuarioId(),
                                    pedidoPago.getPedidoId(),
                                    gp.getNombre(),
                                    gp.getValorTotal());
                        } catch (Exception ex) {
                            log.warn("Error enviando notificación vaca completada: {}", ex.getMessage());
                        }
                    }
                }
                grupoPagoRepository.save(gp);
            }
        } else {
            // BU-03: Validar que el monto aprobado por la pasarela coincida con el del
            // pedido antes de marcarlo como pagado
            if (pedidoPago.getPedidoId() != null && pedidoPago.getGrupoPagoUsuario() == null) {
                try {
                    PedidoClientResponse pedidoReal = orderingClient.getPedido(pedidoPago.getPedidoId(), null)
                            .orElse(null);
                    if (pedidoReal != null && pedidoReal.getValorTotal() != null) {
                        if (pedidoPago.getMonto() == null
                                || pedidoPago.getMonto().compareTo(pedidoReal.getValorTotal()) < 0) {
                            log.error(
                                    "[BU-03] Discrepancia de monto en webhook MP: pagado={} vs pedido={}. NO se confirma a Ordering.",
                                    pedidoPago.getMonto(), pedidoReal.getValorTotal());
                            pedidoPago.setEstadoId(PedidoPago.ESTADO_RECHAZADO);
                            pedidoPagoRepository.save(pedidoPago);
                            return;
                        }
                    }
                } catch (PaymentException pe) {
                    throw pe;
                } catch (Exception ex) {
                    log.error("[BU-03] Error revalidando monto con Ordering en webhook MP: {}", ex.getMessage());
                    throw new PaymentException(
                            "Error validando la integridad del monto del pedido con el servicio de órdenes");
                }
            }

            // Notificar a Ordering (estado 23: Aprobado / Pagado)
            orderingClient.updateOrderStatus(pedidoPago.getPedidoId(), PedidoPago.ESTADO_APROBADO, detailMessage, null,
                    effectiveAuth, terminal,
                    pedidoPago.getMonto(), effectivePaymentMethod);
        }

        // Notificar en tiempo real por WebSocket/Redis el pago aprobado
        notificarCambioEstado(pedidoPago, PedidoPago.ESTADO_APROBADO, "Pago Aprobado", detailMessage);
    }

    private void notificarCambioEstado(PedidoPago pedidoPago, int estadoId, String estadoNombre, String observacion) {
        if (notificationServiceClient == null || pedidoPago == null)
            return;
        try {
            Long arenaIdLong = 1L;
            if (pedidoPago.getArenaId() != null && pedidoPago.getArenaId().matches("\\d+")) {
                arenaIdLong = Long.parseLong(pedidoPago.getArenaId());
            }
            GrupoPago gp = pedidoPago.getGrupoPagoUsuario() != null ? pedidoPago.getGrupoPagoUsuario().getGrupoPago()
                    : null;
            if (gp == null && pedidoPago.getPedidoId() != null) {
                gp = grupoPagoRepository.findByPedidoId(pedidoPago.getPedidoId()).orElse(null);
            }
            Long grupoId = gp != null ? gp.getId() : null;
            String codigoUnico = gp != null ? gp.getCodigoUnico() : null;

            List<Long> usuarios = new ArrayList<>();
            if (pedidoPago.getUsuarioId() != null && pedidoPago.getUsuarioId() > 0)
                usuarios.add(pedidoPago.getUsuarioId());
            if (pedidoPago.getGrupoPagoUsuario() != null && pedidoPago.getGrupoPagoUsuario().getUsuarioId() != null
                    && !usuarios.contains(pedidoPago.getGrupoPagoUsuario().getUsuarioId())) {
                usuarios.add(pedidoPago.getGrupoPagoUsuario().getUsuarioId());
            }
            if (gp != null && gp.getCreacionUsuario() != null && !usuarios.contains(gp.getCreacionUsuario())) {
                usuarios.add(gp.getCreacionUsuario());
            }
            if (gp != null && gp.getId() != null) {
                List<GrupoPagoUsuario> miembros = grupoPagoUsuarioRepository.findByGrupoPagoId(gp.getId());
                for (GrupoPagoUsuario m : miembros) {
                    if (m.getUsuarioId() != null && m.getUsuarioId() > 0 && !usuarios.contains(m.getUsuarioId())) {
                        usuarios.add(m.getUsuarioId());
                    }
                }
            }

            notificationServiceClient.notificarCambioEstadoPagoMultiple(
                    arenaIdLong, usuarios, pedidoPago.getPedidoId(), grupoId, codigoUnico,
                    estadoId, estadoNombre, pedidoPago.getMonto(), observacion);
        } catch (Exception ex) {
            log.warn("Error despachando notificación de cambio de estado en MP: {}", ex.getMessage());
        }
    }

    private String mapEstadoNombre(Integer estadoId) {
        if (estadoId == null)
            return "DESCONOCIDO";
        return switch (estadoId) {
            case 22, 1 -> "INICIADO";
            case 23, 2 -> "APROBADO";
            case 24, 3 -> "RECHAZADO";
            case 25, 4 -> "REVERSADO";
            case 26, 5 -> "ANULADO";
            default -> "ESTADO_" + estadoId;
        };
    }

    private String sanitizeIpAddress(String ip) {
        if (ip == null || ip.isBlank() || "unknown".equalsIgnoreCase(ip.trim())) {
            return null;
        }
        String clean = ip.trim();
        if (clean.contains(",")) {
            clean = clean.split(",")[0].trim();
        }
        if (clean.startsWith("::ffff:")) {
            clean = clean.substring(7).trim();
        }
        if ("::1".equals(clean) || "localhost".equalsIgnoreCase(clean)) {
            clean = "127.0.0.1";
        }
        if (clean.contains(":") && clean.indexOf(':') == clean.lastIndexOf(':')) {
            clean = clean.substring(0, clean.indexOf(':')).trim();
        }
        java.util.regex.Pattern ipv4Pattern = java.util.regex.Pattern.compile(
                "^((25[0-5]|(2[0-4]|1\\d|[1-9]|)\\d)\\.){3}(25[0-5]|(2[0-4]|1\\d|[1-9]|)\\d)$");
        if (ipv4Pattern.matcher(clean).matches()) {
            return clean;
        }
        if (clean.length() >= 7 && clean.contains(":") && !clean.contains(" ")) {
            return clean;
        }
        return null;
    }

    private String sanitizeStreetNumber(String streetNumber, String streetName, String zipCode) {
        if (streetNumber != null && !streetNumber.isBlank()) {
            String trimmed = streetNumber.trim();
            if (trimmed.length() <= 10) {
                return trimmed;
            }
        }

        String source = (streetNumber != null && !streetNumber.isBlank()) ? streetNumber.trim()
                : (streetName != null && !streetName.isBlank() ? streetName.trim() : null);

        if (source != null && source.length() <= 10) {
            return source;
        }

        if (source != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:#|No\\.?|N°)\\s*([A-Za-z0-9\\-]+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(source);
            if (m.find()) {
                String extracted = m.group(1).trim();
                if (!extracted.isEmpty() && extracted.length() <= 10) {
                    return extracted;
                }
            }

            java.util.regex.Matcher mNum = java.util.regex.Pattern
                    .compile("\\b\\d+[A-Za-z0-9\\-]*\\b")
                    .matcher(source);
            if (mNum.find()) {
                String num = mNum.group().trim();
                if (!num.isEmpty() && num.length() <= 10) {
                    return num;
                }
            }
        }

        if (zipCode != null && !zipCode.isBlank()) {
            String cleanZip = zipCode.trim();
            if (cleanZip.length() <= 10) {
                return cleanZip;
            }
        }

        if (source != null) {
            String trimmed = source.substring(0, Math.min(source.length(), 10)).trim();
            if (!trimmed.isEmpty()) {
                return trimmed;
            }
        }

        return "110111";
    }

    private MpOrderRequest.Address mergeAddressFromDto(MpOrderRequest.Address current,
            InitPaymentRequest.AddressDto dto) {
        if (dto == null) {
            return current;
        }
        return mergeAddressFields(current, dto.getStreetName(), dto.getStreetNumber(),
                dto.getNeighborhood(), dto.getCityName(), dto.getZipCode());
    }

    private MpOrderRequest.Address mergeAddressFromExtraParams(MpOrderRequest.Address current,
            Map<String, Object> ep) {
        if (ep == null || ep.isEmpty()) {
            return current;
        }
        String streetName = firstNonBlankExtraParam(ep, "street_name", "streetName", "direccion");
        String streetNumber = firstNonBlankExtraParam(ep, "street_number", "streetNumber", "numeroCalle");
        String neighborhood = firstNonBlankExtraParam(ep, "neighborhood", "barrio");
        String city = firstNonBlankExtraParam(ep, "city", "cityName", "city_name", "ciudad");
        String zipCode = firstNonBlankExtraParam(ep, "zip_code", "zipCode", "codigoPostal", "codigo_postal", "zip");
        return mergeAddressFields(current, streetName, streetNumber, neighborhood, city, zipCode);
    }

    private MpOrderRequest.Address mergeAddressFromUser(MpOrderRequest.Address current, UserClientResponse userInfo) {
        if (userInfo == null) {
            return current;
        }
        boolean hasDireccion = isNonBlank(userInfo.getDireccion());
        String stName = null;
        String stNum = null;
        if (hasDireccion) {
            String dir = userInfo.getDireccion().trim();
            stName = dir;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(.*?)(?:#|No\\.?|N°)\\s*(.*)$", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(dir);
            if (m.find()) {
                String p1 = m.group(1).trim();
                String p2 = m.group(2).trim();
                if (!p1.isEmpty()) {
                    stName = p1;
                }
                if (!p2.isEmpty()) {
                    stNum = p2;
                }
            }
        }
        String city = isNonBlank(userInfo.getCiudad())
                ? userInfo.getCiudad().trim()
                : (hasDireccion ? "Bogota" : null);
        String zip = isNonBlank(userInfo.getCodigoPostal())
                ? userInfo.getCodigoPostal().trim()
                : (hasDireccion ? "110111" : null);
        return mergeAddressFields(current, stName, stNum, city, city, zip);
    }

    private MpOrderRequest.Address mergeAddressFields(MpOrderRequest.Address current, String streetName,
            String streetNumber, String neighborhood, String city, String zipCode) {
        boolean hasIncoming = isNonBlank(streetName) || isNonBlank(streetNumber)
                || isNonBlank(neighborhood) || isNonBlank(city) || isNonBlank(zipCode);
        if (!hasIncoming) {
            return current;
        }
        MpOrderRequest.Address target = current != null ? current : new MpOrderRequest.Address();
        if (!isNonBlank(target.getStreetName()) && isNonBlank(streetName)) {
            target.setStreetName(streetName.trim());
        }
        if (!isNonBlank(target.getStreetNumber()) && isNonBlank(streetNumber)) {
            target.setStreetNumber(streetNumber.trim());
        }
        if (!isNonBlank(target.getCity()) && isNonBlank(city)) {
            target.setCity(city.trim());
        }
        if (!isNonBlank(target.getNeighborhood())) {
            if (isNonBlank(neighborhood)) {
                target.setNeighborhood(neighborhood.trim());
            } else if (isNonBlank(target.getCity())) {
                target.setNeighborhood(target.getCity());
            }
        }
        if (!isNonBlank(target.getZipCode()) && isNonBlank(zipCode)) {
            target.setZipCode(zipCode.trim());
        }
        return target;
    }

    private String firstNonBlankExtraParam(Map<String, Object> ep, String... keys) {
        for (String key : keys) {
            Object val = ep.get(key);
            if (val != null) {
                String str = String.valueOf(val).trim();
                if (!str.isEmpty() && !"null".equalsIgnoreCase(str)) {
                    return str;
                }
            }
        }
        return null;
    }

    private boolean isNonBlank(String val) {
        return val != null && !val.isBlank();
    }

    private String[] sanitizePhone(String phone, String areaCode) {
        String cleanArea = (areaCode != null && !areaCode.isBlank()) ? areaCode.replaceAll("\\D", "") : "57";
        if (cleanArea.isBlank()) {
            cleanArea = "57";
        }
        if (phone == null || phone.isBlank()) {
            return new String[] { cleanArea, null };
        }
        String digits = phone.replaceAll("\\D", "");
        if (digits.startsWith(cleanArea) && digits.length() > cleanArea.length() + 6) {
            digits = digits.substring(cleanArea.length());
        }
        return new String[] { cleanArea, digits.isBlank() ? null : digits };
    }

    private String normalizeIdentificationType(String docType, Integer tipoDocId) {
        if (docType != null && !docType.isBlank()) {
            String clean = docType.trim().toUpperCase();
            if ("PP".equals(clean) || "PASAPORTE".equals(clean) || "PASSPORT".equals(clean) || "PA".equals(clean)) {
                return "PAS";
            }
            if ("CC".equals(clean) || "CEDULA".equals(clean) || "CÉDULA".equals(clean) || "1".equals(clean)) {
                return "CC";
            }
            if ("CE".equals(clean) || "CEDULA_EXTRANJERIA".equals(clean) || "EXTRANJERIA".equals(clean)
                    || "2".equals(clean)) {
                return "CE";
            }
            if ("NIT".equals(clean) || "RUT".equals(clean) || "4".equals(clean)) {
                return "NIT";
            }
            if ("TI".equals(clean) || "TARJETA_IDENTIDAD".equals(clean) || "TARJETA IDENTIDAD".equals(clean)
                    || "5".equals(clean)) {
                return "TI";
            }
            if ("RC".equals(clean) || "REGISTRO_CIVIL".equals(clean) || "REGISTRO CIVIL".equals(clean)
                    || "6".equals(clean)) {
                return "RC";
            }
            if ("TE".equals(clean)) {
                return "TE";
            }
            if ("DI".equals(clean) || "DNI".equals(clean)) {
                return "DI";
            }
            if ("OTRO".equals(clean) || "OTHER".equals(clean)) {
                return "Otro";
            }
            // Valores estrictos soportados por Mercado Pago Orders API:
            // 'CC', 'CE', 'NIT', 'Otro', 'RC', 'TI', 'TE', 'PAS', 'DI'
            if ("CC".equalsIgnoreCase(clean))
                return "CC";
            if ("CE".equalsIgnoreCase(clean))
                return "CE";
            if ("NIT".equalsIgnoreCase(clean))
                return "NIT";
            if ("RC".equalsIgnoreCase(clean))
                return "RC";
            if ("TI".equalsIgnoreCase(clean))
                return "TI";
            if ("TE".equalsIgnoreCase(clean))
                return "TE";
            if ("PAS".equalsIgnoreCase(clean))
                return "PAS";
            if ("DI".equalsIgnoreCase(clean))
                return "DI";
            if ("OTRO".equalsIgnoreCase(clean))
                return "Otro";
        }

        if (tipoDocId != null) {
            return switch (tipoDocId) {
                case 1 -> "CC";
                case 2 -> "CE";
                case 3 -> "PAS";
                case 4 -> "NIT";
                case 5 -> "TI";
                case 6 -> "RC";
                default -> "CC";
            };
        }

        return "CC";
    }

    private String resolveDefaultStatementDescriptor(String arenaId) {
        if (mercadoPagoProperties.getStatementDescriptor() != null
                && !mercadoPagoProperties.getStatementDescriptor().isBlank()) {
            String desc = mercadoPagoProperties.getStatementDescriptor().trim();
            String lower = desc.toLowerCase();
            if (lower.contains("daviarena") || lower.contains("daviar")) {
                return "BiteUp DAVI";
            }
            return desc.length() > 13 ? desc.substring(0, 13).trim() : desc;
        }
        String arenaName = "DAVI";
        if (arenaId != null && !arenaId.isBlank()) {
            if ("2".equals(arenaId.trim()) || "movistar".equalsIgnoreCase(arenaId.trim())) {
                arenaName = "MOVI";
            } else if ("1".equals(arenaId.trim()) || arenaId.trim().toLowerCase().startsWith("davi")) {
                arenaName = "DAVI";
            } else if (!arenaId.trim().matches("\\d+")) {
                arenaName = arenaId.trim();
            }
        }
        String descriptor = "BiteUp " + arenaName;
        return descriptor.length() > 13 ? descriptor.substring(0, 13).trim() : descriptor;
    }

    private String obtenerFechaRegistroUsuarioAuth(Long usuarioId) {
        if (entityManager == null || usuarioId == null || usuarioId <= 0) {
            return null;
        }
        try {
            List<?> result = entityManager.createNativeQuery(
                    "SELECT creacion_fecha FROM auth.usuario WHERE id = :uid").setParameter("uid", usuarioId)
                    .getResultList();
            if (result != null && !result.isEmpty() && result.get(0) != null) {
                Object val = result.get(0);
                if (val instanceof java.sql.Timestamp ts) {
                    return ts.toInstant().atZone(java.time.ZoneId.of("America/Bogota"))
                            .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                } else if (val instanceof java.time.LocalDateTime ldt) {
                    return ldt.atZone(java.time.ZoneId.of("America/Bogota"))
                            .format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                } else if (val instanceof java.time.OffsetDateTime odt) {
                    return odt.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME);
                } else {
                    return val.toString();
                }
            }
        } catch (Exception ex) {
            log.warn("No se pudo consultar auth.usuario.creacion_fecha para usuarioId {}: {}", usuarioId,
                    ex.getMessage());
        }
        return null;
    }

    private BigDecimal calcularValorTotalOficial(PedidoClientResponse pedidoInfo, List<Long> pedidoIds) {
        BigDecimal total = pedidoInfo.getValorTotal() != null ? pedidoInfo.getValorTotal() : BigDecimal.ZERO;
        if (pedidoInfo.getSubpedidos() != null && !pedidoInfo.getSubpedidos().isEmpty()) {
            for (PedidoClientResponse sub : pedidoInfo.getSubpedidos()) {
                if (sub.getValorTotal() != null && sub.getValorTotal().compareTo(BigDecimal.ZERO) > 0) {
                    total = total.add(sub.getValorTotal());
                }
            }
        } else if (pedidoIds != null && !pedidoIds.isEmpty()) {
            for (Long otroPedidoId : pedidoIds) {
                if (otroPedidoId != null && !otroPedidoId.equals(pedidoInfo.getId())) {
                    try {
                        PedidoClientResponse otro = orderingClient.getPedido(otroPedidoId, null).orElse(null);
                        if (otro != null && otro.getValorTotal() != null
                                && Objects.equals(otro.getUsuarioId(), pedidoInfo.getUsuarioId())
                                && otro.getValorTotal().compareTo(BigDecimal.ZERO) > 0) {
                            total = total.add(otro.getValorTotal());
                        }
                    } catch (Exception ex) {
                        log.warn("[BU-03] No se pudo consultar el pedido hermano #{} para validar monto total: {}",
                                otroPedidoId, ex.getMessage());
                    }
                }
            }
        }
        return total;
    }

    private BigDecimal calcularDescuentoTotalOrdering(PedidoClientResponse pedidoInfo, List<Long> pedidoIds) {
        if (pedidoInfo == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal descuento = pedidoInfo.getDescuentoTotal() != null ? pedidoInfo.getDescuentoTotal()
                : BigDecimal.ZERO;
        if (pedidoInfo.getSubpedidos() != null && !pedidoInfo.getSubpedidos().isEmpty()) {
            for (PedidoClientResponse sub : pedidoInfo.getSubpedidos()) {
                if (sub.getDescuentoTotal() != null && sub.getDescuentoTotal().compareTo(BigDecimal.ZERO) > 0) {
                    descuento = descuento.add(sub.getDescuentoTotal());
                }
            }
        } else if (pedidoIds != null && !pedidoIds.isEmpty()) {
            for (Long otroPedidoId : pedidoIds) {
                if (otroPedidoId != null && !otroPedidoId.equals(pedidoInfo.getId())) {
                    try {
                        PedidoClientResponse otro = orderingClient.getPedido(otroPedidoId, null).orElse(null);
                        if (otro != null && otro.getDescuentoTotal() != null
                                && Objects.equals(otro.getUsuarioId(), pedidoInfo.getUsuarioId())
                                && otro.getDescuentoTotal().compareTo(BigDecimal.ZERO) > 0) {
                            descuento = descuento.add(otro.getDescuentoTotal());
                        }
                    } catch (Exception ex) {
                        log.warn("[BU-03] No se pudo consultar el descuento del pedido hermano #{}: {}",
                                otroPedidoId, ex.getMessage());
                    }
                }
            }
        }
        return descuento;
    }

    private BigDecimal calcularSubtotalProductos(PedidoClientResponse pedidoInfo, List<Long> pedidoIds) {
        BigDecimal subtotal = BigDecimal.ZERO;
        if (pedidoInfo.getItems() != null && !pedidoInfo.getItems().isEmpty()) {
            for (var it : pedidoInfo.getItems()) {
                if (it.getSubtotal() != null && it.getSubtotal().compareTo(BigDecimal.ZERO) > 0) {
                    subtotal = subtotal.add(it.getSubtotal());
                } else if (it.getPrecioUnitario() != null && it.getCantidad() != null) {
                    subtotal = subtotal.add(it.getPrecioUnitario().multiply(BigDecimal.valueOf(it.getCantidad())));
                }
            }
        }
        if (pedidoInfo.getSubpedidos() != null && !pedidoInfo.getSubpedidos().isEmpty()) {
            for (PedidoClientResponse sub : pedidoInfo.getSubpedidos()) {
                if (sub.getItems() != null) {
                    for (var it : sub.getItems()) {
                        if (it.getSubtotal() != null && it.getSubtotal().compareTo(BigDecimal.ZERO) > 0) {
                            subtotal = subtotal.add(it.getSubtotal());
                        } else if (it.getPrecioUnitario() != null && it.getCantidad() != null) {
                            subtotal = subtotal
                                    .add(it.getPrecioUnitario().multiply(BigDecimal.valueOf(it.getCantidad())));
                        }
                    }
                }
            }
        }

        // Si no se pudo derivar de los items pero se conoce el cargo por servicio o
        // tarifa adicional
        if (subtotal.compareTo(BigDecimal.ZERO) <= 0) {
            BigDecimal totalOficial = calcularValorTotalOficial(pedidoInfo, pedidoIds);
            BigDecimal totalCargo = pedidoInfo.getCargoServicio() != null ? pedidoInfo.getCargoServicio()
                    : BigDecimal.ZERO;
            if (pedidoInfo.getSubpedidos() != null) {
                for (var s : pedidoInfo.getSubpedidos()) {
                    if (s.getCargoServicio() != null)
                        totalCargo = totalCargo.add(s.getCargoServicio());
                }
            }
            subtotal = totalOficial.subtract(totalCargo);
            if (subtotal.compareTo(BigDecimal.ZERO) < 0) {
                subtotal = totalOficial;
            }
        }
        return subtotal;
    }
}
