A throwaway Samba and SSH server for the contract tests. It only listens on this computer.

    docker build -t fwx-test testserver
    docker run -d --name fwx-test -p 127.0.0.1:4445:445 -p 127.0.0.1:2222:22 fwx-test
    FWX_TEST_SERVERS=1 ./gradlew testDebugUnitTest

User `tester`, password `secret`. From an Android emulator the address is 10.0.2.2.
