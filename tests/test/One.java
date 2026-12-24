package app.hop;
public class One { public static void main(String[] a) { org.junit.runner.Result r = new org.junit.runner.JUnitCore().run(org.junit.runner.Request.method(AppTest.class, a[0])); r.getFailures().forEach(f -> System.out.println(f.getTrace())); System.out.println(r.wasSuccessful() ? "PASSED " + a[0] : "FAILED"); System.exit(0); } }
