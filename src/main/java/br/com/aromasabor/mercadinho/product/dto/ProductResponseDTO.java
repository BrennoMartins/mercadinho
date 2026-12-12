package br.com.aromasabor.mercadinho.product.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ProductResponseDTO {

    private Long id;

    @Schema(description = "Código de fábrica informado no cadastro; não representa necessariamente um EAN/GTIN")
    private String barcode;

    @Schema(description = "Código interno gerado pelo backend quando o produto não possui código de fábrica")
    private String internalCode;
    private String name;
    private CategoryResponseDTO category;
    private BigDecimal price;
    private BigDecimal costPrice;
    private Integer stock;
    private Boolean active;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
