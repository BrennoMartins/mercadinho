package br.com.aromasabor.mercadinho.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class CorsConfig implements WebMvcConfigurer {

    private final String[] allowedOrigins;
    private final boolean barcodeNullOrigin;

    public CorsConfig(@Value("${app.cors.allowed-origins:}") String origins,
                      @Value("${app.cors.barcode-null-origin:false}") boolean barcodeNullOrigin) {
        this.allowedOrigins = Arrays.stream(origins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .map(CorsConfig::validateOrigin)
                .toArray(String[]::new);
        this.barcodeNullOrigin = barcodeNullOrigin;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        List<String> barcodeOrigins = new ArrayList<>(Arrays.asList(allowedOrigins));
        if (barcodeNullOrigin) {
            barcodeOrigins.add("null");
        }
        registry.addMapping("/api/products/barcode/**")
                .allowedOrigins(barcodeOrigins.toArray(String[]::new))
                .allowedMethods("GET")
                .allowedHeaders("Content-Type", "Accept")
                .allowCredentials(false);
        registry.addMapping("/api/**")
                .allowedOrigins(allowedOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE")
                .allowedHeaders("Content-Type", "Accept")
                .allowCredentials(false);
    }

    private static String validateOrigin(String origin) {
        URI uri;
        try {
            uri = URI.create(origin);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid CORS origin; expected an exact HTTP(S) origin");
        }
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawPath() == null || !uri.getRawPath().isEmpty()
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Invalid CORS origin; expected an exact HTTP(S) origin");
        }
        return origin;
    }
}
