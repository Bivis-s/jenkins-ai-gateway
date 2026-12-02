package io.jgw.core;

/**
 * Risk class of an operation. The UI shows READ and MUTATE operations in separate sections; a bulk change names one
 * class and may only contain operations of that class (decision E25). MUTATE operations are shown with a warning.
 *
 * <p>The risk class says what an operation may do to Jenkins, not how it is called: the HTTP method and where the
 * parameters travel are {@link OperationDescriptor#method()} (GET: query string; POST: JSON body). A MUTATE operation
 * is always POST; a READ operation is usually GET but may be POST when its parameters are nested or must not travel
 * in a URL ({@code batches.draft}, decision C26).
 */
public enum RiskClass {
    /** Sends no request that changes Jenkins state. */
    READ,
    /** Changes Jenkins state (starts or stops builds). Always {@code POST} with a JSON body. */
    MUTATE
}
