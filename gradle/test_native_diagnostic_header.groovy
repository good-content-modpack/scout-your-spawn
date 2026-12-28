// Unit check the actual diagnostic parser without configuring or starting Forge.
def source = new File('gradle/native-gametest-fixture.gradle').text
def guard = source.substring(source.indexOf('def verifyNativeDiagnostics'), source.indexOf('def verifyNativeDirectory'))
def checkHeader = new GroovyShell().evaluate('class GradleException extends RuntimeException { GradleException(String s) { super(s) } }\n' + guard + '\nreturn verifyNativeDiagnostics')
checkHeader('[10:03:22] [main/INFO] Received [worker/ERROR]')
checkHeader('[17Oct2026 11:31:27.496] [main/INFO] [example/]: Received [worker/FATAL]')
for (String line : ['[10:03:22] [main/ERROR] not okay',
                    '[17Oct2026 11:31:27.496] [Server thread/FATAL] [example/]: not okay']) {
    try {
        checkHeader(line)
        assert false : 'Failed to reject ' + line
    } catch (RuntimeException rejected) {
        assert rejected.message.contains('ERROR/FATAL')
    }
}
println('Native diagnostic header unit passed')
