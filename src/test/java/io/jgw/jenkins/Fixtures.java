package io.jgw.jenkins;

/** Jenkins JSON snippets modelled on integration/jenkins/API-NOTES.md. */
final class Fixtures {

    static final String FREESTYLE_PATH = "/job/demo/job/freestyle-params";

    private Fixtures() {
    }

    static String job(String fullName, String clazz, String extra) {
        String name = fullName.substring(fullName.lastIndexOf('/') + 1);
        return "{\"_class\":\"" + clazz + "\",\"fullName\":\"" + fullName + "\",\"name\":\"" + name + "\""
                + (extra == null || extra.isEmpty() ? "" : "," + extra) + "}";
    }

    static String freestyle(String fullName, String extra) {
        return job(fullName, "hudson.model.FreeStyleProject", extra);
    }

    /** The parameter definitions of demo/freestyle-params. */
    static final String FREESTYLE_PARAMS = """
            "buildable":true,"description":"Freestyle job with parameters","inQueue":false,
            "lastBuild":{"number":2},"lastCompletedBuild":{"number":2},"lastSuccessfulBuild":{"number":2},"lastFailedBuild":null,
            "property":[{"_class":"hudson.model.ParametersDefinitionProperty","parameterDefinitions":[
             {"_class":"hudson.model.StringParameterDefinition","defaultParameterValue":{"_class":"hudson.model.StringParameterValue","value":"hello"},"name":"GREETING","type":"StringParameterDefinition"},
             {"_class":"hudson.model.TextParameterDefinition","defaultParameterValue":{"_class":"hudson.model.TextParameterValue","value":"line one\\nline two"},"name":"NOTES","type":"TextParameterDefinition"},
             {"_class":"hudson.model.BooleanParameterDefinition","defaultParameterValue":{"_class":"hudson.model.BooleanParameterValue","value":false},"name":"FLAG","type":"BooleanParameterDefinition"},
             {"_class":"hudson.model.ChoiceParameterDefinition","defaultParameterValue":{"_class":"hudson.model.StringParameterValue","value":"dev"},"name":"TARGET","type":"ChoiceParameterDefinition","choices":["dev","staging","prod"]},
             {"_class":"hudson.model.PasswordParameterDefinition","defaultParameterValue":{"_class":"hudson.model.PasswordParameterValue","value":"default-secret-pw"},"name":"SECRET_PW","type":"PasswordParameterDefinition"},
             {"_class":"com.cloudbees.plugins.credentials.CredentialsParameterDefinition","defaultParameterValue":{"_class":"com.cloudbees.plugins.credentials.CredentialsParameterValue","value":"demo-secret-text"},"name":"DEPLOY_CREDENTIALS","type":"CredentialsParameterDefinition"}
            ]},{}]""";

    /** A finished build of demo/freestyle-params with all parameter kinds and two artifacts. */
    static final String FREESTYLE_BUILD_2 = """
            {"_class":"hudson.model.FreeStyleBuild","number":2,"displayName":"#2","result":"SUCCESS","building":false,
             "timestamp":1794869552879,"duration":115,"estimatedDuration":93,
             "actions":[{"_class":"hudson.model.ParametersAction","parameters":[
               {"_class":"hudson.model.StringParameterValue","name":"GREETING","value":"hi there"},
               {"_class":"hudson.model.BooleanParameterValue","name":"FLAG","value":true},
               {"_class":"hudson.model.PasswordParameterValue","name":"SECRET_PW","value":"leaked-password-value"},
               {"_class":"com.cloudbees.plugins.credentials.CredentialsParameterValue","name":"DEPLOY_CREDENTIALS","value":"demo-secret-text"}]},
              {"_class":"hudson.model.CauseAction","causes":[{"_class":"hudson.model.Cause$UserIdCause","shortDescription":"Started by user gateway-test"}]},{}],
             "changeSet":{"items":[{"commitId":"0123456789abcdef0123","msg":"Fix the thing\\nmore details","author":{"fullName":"Dev One"}}]},
             "artifacts":[{"relativePath":"out/nested/data.bin","fileName":"data.bin"},{"relativePath":"out/result.txt","fileName":"result.txt"}]}""";

    static FakeJenkins freestyle(FakeJenkins j) {
        j.json(FREESTYLE_PATH + "/api/json", freestyle("demo/freestyle-params", FREESTYLE_PARAMS));
        j.json(FREESTYLE_PATH + "/2/api/json", FREESTYLE_BUILD_2);
        j.json(FREESTYLE_PATH + "/lastBuild/api/json", FREESTYLE_BUILD_2);
        return j;
    }
}
