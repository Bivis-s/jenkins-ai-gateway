package io.jgw.batch;

/**
 * The batch store cannot be used ({@link BatchStore#status()} is not {@link BatchStoreStatus#OK}, or a statement
 * failed). The message is safe to show: it never contains SQL, values or paths.
 */
public class BatchStoreUnavailableException extends RuntimeException {

    public BatchStoreUnavailableException(String message) {
        super(message);
    }
}
