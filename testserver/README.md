A throwaway Samba, SSH, FTP and WebDAV server for the contract tests. It only listens on this computer.

    docker build -t fwx-test testserver
    docker run -d --name fwx-test -p 127.0.0.1:4445:445 -p 127.0.0.1:2222:22 -p 127.0.0.1:2121-2124:2121-2124 -p 127.0.0.1:21100-21109:21100-21109 -p 127.0.0.1:21200-21209:21200-21209 -p 127.0.0.1:21300-21309:21300-21309 -p 127.0.0.1:8080:80 -p 127.0.0.1:8443:8443 fwx-test
    FWX_TEST_SERVERS=1 ./gradlew testDebugUnitTest

User `tester`, password `secret`. From an Android emulator the address is 10.0.2.2.
