FROM alpine:3
RUN apk add --no-cache samba openssh-server openssh-sftp-server && adduser -D tester && echo 'tester:secret' | chpasswd && (echo secret; echo secret) | smbpasswd -a -s tester && ssh-keygen -A && mkdir -p /srv/media /srv/public /srv/few /home/tester/files && chown -R tester /srv /home/tester && chmod 777 /srv/public /srv/few
RUN printf '[global]\nserver min protocol = SMB2\nmap to guest = Bad User\nload printers = no\n[media]\npath=/srv/media\nwritable=yes\nvalid users=tester\n[public]\npath=/srv/public\nguest ok=yes\nwritable=yes\n[few]\npath=/srv/few\nguest ok=yes\nwritable=yes\nmax connections=2\n' > /etc/samba/smb.conf
# vsftpd with encryption, which only has old-style listings, and proftpd without, with modern ones.
# The vsftpd on port 2123 insists that data connections resume the TLS session, as most servers do. Desktop
# Java can't do that, since it finds the lifetime of the tickets too long; the test on Android uses this one.
RUN apk add --no-cache vsftpd proftpd openssl apache2 apache2-ssl apache2-webdav apache2-utils apr-util-dbm_gdbm \
 && openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -subj /CN=fwx-test -keyout /etc/fwx.key -out /etc/fwx.crt \
 && printf 'listen=YES\nlisten_port=2121\nbackground=YES\nlocal_enable=YES\nwrite_enable=YES\nseccomp_sandbox=NO\npasv_min_port=21100\npasv_max_port=21109\nssl_enable=YES\nrsa_cert_file=/etc/fwx.crt\nrsa_private_key_file=/etc/fwx.key\nmdtm_write=YES\nmax_per_ip=3\n' > /etc/vsftpd/strict.conf \
 && sed 's/2121/2123/;s/2110/2130/;s/2110/2130/' -i /etc/vsftpd/strict.conf && (cat /etc/vsftpd/strict.conf; printf 'listen_port=2121\npasv_min_port=21100\npasv_max_port=21109\nrequire_ssl_reuse=NO\n') > /etc/vsftpd/vsftpd.conf \
 && printf 'ServerName fwx\nServerType standalone\nDefaultServer on\nPort 2122\nUseIPv6 off\nPassivePorts 21200 21209\nUser proftpd\nGroup proftpd\nUmask 022\nAllowOverwrite on\nRequireValidShell off\nWtmpLog off\n' > /etc/proftpd/proftpd.conf \
 && mkdir -p /srv/dav /var/lib/dav /run/apache2 /run/proftpd && chown -R apache:apache /srv/dav /var/lib/dav \
 && htpasswd -bc /etc/apache2/basic tester secret && (echo -n 'tester:fwx:'; echo -n 'tester:fwx:secret' | md5sum | cut -d' ' -f1) > /etc/apache2/digest \
 && rm /etc/apache2/conf.d/dav.conf /etc/apache2/conf.d/ssl.conf \
 && printf 'ServerName fwx\nListen 8443\nLoadModule auth_digest_module modules/mod_auth_digest.so\nLoadModule dav_module modules/mod_dav.so\nLoadModule dav_fs_module modules/mod_dav_fs.so\nLoadModule ssl_module modules/mod_ssl.so\nDavLockDB /var/lib/dav/lockdb\nAlias /webdav /srv/dav\n<Directory /srv/dav>\nDav On\n</Directory>\n<VirtualHost *:80>\n<Location /webdav>\nAuthType Digest\nAuthName fwx\nAuthUserFile /etc/apache2/digest\nRequire valid-user\n</Location>\n</VirtualHost>\n<VirtualHost *:8443>\nSSLEngine on\nSSLCertificateFile /etc/fwx.crt\nSSLCertificateKeyFile /etc/fwx.key\n<Location /webdav>\nAuthType Basic\nAuthName fwx\nAuthUserFile /etc/apache2/basic\nRequire valid-user\n</Location>\n</VirtualHost>\n' > /etc/apache2/conf.d/fwx.conf
CMD smbd --no-process-group -D && vsftpd /etc/vsftpd/vsftpd.conf && vsftpd /etc/vsftpd/strict.conf && proftpd && httpd && exec /usr/sbin/sshd -D -e
