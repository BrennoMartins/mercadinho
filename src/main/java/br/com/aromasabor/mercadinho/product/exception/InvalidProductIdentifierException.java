package br.com.aromasabor.mercadinho.product.exception;

public class InvalidProductIdentifierException extends RuntimeException {

    public InvalidProductIdentifierException(String message) {
        super(message);
    }
}
