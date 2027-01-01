sudo modprobe mac80211_hwsim radios=3; sleep 1
sudo systemctl start NetworkManager
i=0; for w in $(ls /sys/class/net | grep wl); do W[$i]=$w; i=$((i+1)); done; echo "radios ${W[*]}"
for k in 1 2; do sudo ip netns add ap$k; sudo iw phy $(cat /sys/class/net/${W[$k]}/phy80211/name) set netns name ap$k; done
ap(){ # ns dev ssid pass addr
 printf "interface=$2\nssid=$3\nhw_mode=g\nchannel=$6\nwpa=2\nwpa_key_mgmt=WPA-PSK\nrsn_pairwise=CCMP\nwpa_passphrase=$4\n" > $1.conf
 sudo ip netns exec $1 ip link set lo up; sudo ip netns exec $1 ip addr add $5.1/24 dev $2
 sudo systemd-run -q --unit ho$1 ip netns exec $1 hostapd /home/t/$1.conf; sleep 1
 sudo systemd-run -q --unit dh$1 ip netns exec $1 dnsmasq -k -p0 --dhcp-range=$5.10,$5.20,1h -i $2 --leasefile-ro; }
ap ap1 ${W[1]} HomeNet homepassword 192.168.60 1
ap ap2 ${W[2]} DIRECT-xy-FolderWorX secretsecret20chars0 192.168.49 6
rm -f /tmp/br; sudo systemd-run -q --unit b1 socat UNIX-LISTEN:/tmp/br,fork,mode=777 TCP:10.77.0.2:7000
sudo systemd-run -q --unit b2 ip netns exec ap2 socat TCP-LISTEN:7000,fork,reuseaddr UNIX-CONNECT:/tmp/br
sleep 2; sudo nmcli dev wifi connect HomeNet password homepassword 2>&1 | tail -1; nmcli -t dev | head -3
