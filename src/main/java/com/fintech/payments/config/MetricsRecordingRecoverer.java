package com.fintech.payments.config;

import com.fintech.payments.observability.metrics.PaymentsMetrics;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.support.serializer.DeserializationException;
import org.springframework.kafka.support.serializer.SerializationUtils;

/**
 * Декоратор над recoverer'ом: делегирует публикацию в DLT и считает метрику.
 *
 * Зачем обёртка: DeadLetterPublishingRecoverer — финальный шаг политики ошибок,
 * и только здесь точно известно, что запись действительно ушла в DLT
 * (инкремент после успешного delegate.accept). Причина берётся из заголовка
 * ErrorHandlingDeserializer или из цепочки cause, а не из текста исключения:
 * текст нестабилен и превратил бы тег в неограниченное множество значений.
 */
class MetricsRecordingRecoverer implements ConsumerRecordRecoverer {

	static final String REASON_DESERIALIZATION = "deserialization";
	static final String REASON_EXCEPTION = "exception";

	private static final int MAX_CAUSE_DEPTH = 10;

	private final ConsumerRecordRecoverer delegate;
	private final PaymentsMetrics metrics;

	MetricsRecordingRecoverer(ConsumerRecordRecoverer delegate, PaymentsMetrics metrics) {
		this.delegate = delegate;
		this.metrics = metrics;
	}

	@Override
	public void accept(ConsumerRecord<?, ?> record, Exception exception) {
		delegate.accept(record, exception);
		metrics.dltPublished(isDeserializationFailure(record, exception) ? REASON_DESERIALIZATION : REASON_EXCEPTION);
	}

	private static boolean isDeserializationFailure(ConsumerRecord<?, ?> record, Exception exception) {
		return record.headers().lastHeader(SerializationUtils.VALUE_DESERIALIZER_EXCEPTION_HEADER) != null
				|| record.headers().lastHeader(SerializationUtils.KEY_DESERIALIZER_EXCEPTION_HEADER) != null
				|| hasCause(exception, DeserializationException.class);
	}

	private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
		var current = throwable;
		for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
			if (type.isInstance(current)) {
				return true;
			}
			current = current.getCause();
		}
		return false;
	}
}
