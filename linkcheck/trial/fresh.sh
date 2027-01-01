# Everything Bluetooth from scratch. $1: number of this machine
sudo systemctl stop phone hci relay btemu bluetooth 2>/dev/null; sudo systemctl reset-failed phone hci relay btemu 2>/dev/null; sudo rm -rf /var/lib/bluetooth/*
if [ $1 = 2 ]; then sudo systemd-run -q --unit btemu btvirt -t -B -l1; sleep 1; sudo systemd-run -q --unit relay socat TCP-LISTEN:45560,bind=10.77.0.2,fork,reuseaddr TCP:127.0.0.1:45550
else sudo systemd-run -q --unit hci python3 /home/t/hci.py; fi
sleep 1; sudo systemctl start bluetooth; sleep 1; bluetoothctl power on | tail -1
[ $1 = 2 ] && sudo systemd-run -q --unit phone java -cp "/home/t/trial/*" org.folderworx.check.PretendPhoneKt listen DIRECT-xy-FolderWorX secretsecret20chars0 192.168.49.1 7000; sleep 1
