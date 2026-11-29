#!/bin/sh
# Stage "Test" of demo/pipeline-stages. Writes a JUnit report; when FAIL=true one test fails
# and the step exits 1 after printing a recognizable error line.
set -eu
rm -rf reports
mkdir -p reports

if [ "${FAIL:-false}" = "true" ]; then
  answer='<testcase classname="demo.CalculatorTest" name="answerIs42" time="0.050">
    <failure message="expected 42 but got 41" type="java.lang.AssertionError">java.lang.AssertionError: expected 42 but got 41
    at demo.CalculatorTest.answerIs42(CalculatorTest.java:42)
    at java.base/jdk.internal.reflect.DirectMethodHandleAccessor.invoke(DirectMethodHandleAccessor.java:103)
    at org.junit.runners.model.FrameworkMethod.invokeExplosively(FrameworkMethod.java:59)</failure>
    <system-out>computing the answer...</system-out>
  </testcase>'
  failures=1
else
  answer='<testcase classname="demo.CalculatorTest" name="answerIs42" time="0.050"/>'
  failures=0
fi

cat > reports/TEST-demo.CalculatorTest.xml <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="demo.CalculatorTest" tests="5" failures="${failures}" errors="0" skipped="1" time="0.120">
  <testcase classname="demo.CalculatorTest" name="addsNumbers" time="0.010"/>
  <testcase classname="demo.CalculatorTest" name="subtractsNumbers" time="0.020"/>
  <testcase classname="demo.CalculatorTest" name="multipliesNumbers" time="0.030"/>
  <testcase classname="demo.CalculatorTest" name="dividesByZero" time="0.000">
    <skipped message="division by zero is not implemented yet"/>
  </testcase>
  ${answer}
</testsuite>
EOF

cat > reports/TEST-demo.StringUtilsTest.xml <<'EOF'
<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="demo.StringUtilsTest" tests="2" failures="0" errors="0" skipped="0" time="0.004">
  <testcase classname="demo.StringUtilsTest" name="trimsWhitespace" time="0.002"/>
  <testcase classname="demo.StringUtilsTest" name="reversesString" time="0.002"/>
</testsuite>
EOF

echo "Running tests..."
echo "Tests run: 7, Failures: ${failures}, Skipped: 1"
if [ "${failures}" -ne 0 ]; then
  echo "ERROR: assertion failed: expected 42 but got 41"
  exit 1
fi
echo "All tests passed"
