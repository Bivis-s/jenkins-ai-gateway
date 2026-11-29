package io.jgw.core;

/**
 * Wire type of an operation parameter, and the Java type {@link ValidatedParams} returns for it.
 *
 * <table>
 *   <caption>Accepted input and resulting Java type</caption>
 *   <tr><th>Type</th><th>Query string (GET)</th><th>JSON body (POST)</th><th>Java value</th></tr>
 *   <tr><td>STRING</td><td>any text</td><td>string</td><td>{@link String}</td></tr>
 *   <tr><td>INT</td><td>{@code -?[0-9]+}</td><td>integral number</td><td>{@link Long}</td></tr>
 *   <tr><td>BOOL</td><td>{@code true}/{@code false}</td><td>boolean</td><td>{@link Boolean}</td></tr>
 *   <tr><td>OBJECT</td><td>not allowed</td><td>object of string/boolean values</td>
 *       <td>{@code Map<String,String>} (booleans become {@code "true"}/{@code "false"})</td></tr>
 *   <tr><td>JOB</td><td>job full name</td><td>string</td><td>{@link JobName}</td></tr>
 *   <tr><td>BUILD</td><td>number or alias</td><td>positive integer or alias string</td><td>{@link BuildRef}</td></tr>
 *   <tr><td>RUN_LIST</td><td>not allowed</td><td>array of objects with {@code job}/{@code run} and
 *       {@code parameters}</td><td>{@code List<}{@link RunSpec}{@code >}</td></tr>
 * </table>
 */
public enum ParamType {
    STRING("string"),
    INT("integer"),
    BOOL("boolean"),
    OBJECT("object"),
    JOB("job full name"),
    BUILD("build number or alias"),
    RUN_LIST("array of run objects");

    private final String label;

    ParamType(String label) {
        this.label = label;
    }

    /** Human-readable type name used in the agent help. */
    public String label() {
        return label;
    }
}
