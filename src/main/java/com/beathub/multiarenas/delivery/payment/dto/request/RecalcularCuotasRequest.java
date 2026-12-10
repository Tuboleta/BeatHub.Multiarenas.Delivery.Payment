package com.beathub.multiarenas.delivery.payment.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RecalcularCuotasRequest {

    @Builder.Default
    private String divisionTipo = "EQUITATIVA";

    @Min(value = 2, message = "La cantidad de personas en la vaca debe ser al menos 2")
    @Max(value = 8, message = "La cantidad máxima de personas por vaca es 8")
    private Integer cantidadPersonas;
}
