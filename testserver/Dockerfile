FROM alpine:3
RUN apk add --no-cache samba openssh-server openssh-sftp-server && adduser -D tester && echo 'tester:secret' | chpasswd && (echo secret; echo secret) | smbpasswd -a -s tester && ssh-keygen -A && mkdir -p /srv/media /srv/public /srv/few /home/tester/files && chown -R tester /srv /home/tester && chmod 777 /srv/public /srv/few
RUN printf '[global]\nserver min protocol = SMB2\nmap to guest = Bad User\nload printers = no\n[media]\npath=/srv/media\nwritable=yes\nvalid users=tester\n[public]\npath=/srv/public\nguest ok=yes\nwritable=yes\n[few]\npath=/srv/few\nguest ok=yes\nwritable=yes\nmax connections=2\n' > /etc/samba/smb.conf
CMD smbd --no-process-group -D && exec /usr/sbin/sshd -D -e
