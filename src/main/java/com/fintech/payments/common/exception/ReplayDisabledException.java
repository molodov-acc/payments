package com.fintech.payments.common.exception;

/**
 * Операторская функция выключена конфигурацией (kill switch).
 *
 * 503, а не 404: эндпоинт существует, но временно не работает — оператору нужно
 * видеть причину («replay disabled»), а не гадать, опечатался ли он в URL.
 */
public class ReplayDisabledException extends RuntimeException {

	public ReplayDisabledException(String message) {
		super(message);
	}
}
