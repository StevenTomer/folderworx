# Connection check

Finds out how a Windows or Linux computer can reach FolderWorX on a phone: over Bluetooth, over a shared network, and over
a private Wi-Fi network that the phone opens. It reads and changes no files. It uses the app's own link code.

`trial/` holds what is needed to try it between two Linux virtual machines: `btvirt` (from bluez-test-tools) plays the
radio for both, `hci.py` connects the second machine to it, `mac80211_hwsim` and `hostapd` play the Wi-Fi networks, and
`PretendPhone` in the tests plays the phone. Start the emulator afresh before every run: it remembers old keys and then
breaks connections.

Learned so far, for the app:
- BlueZ connects to a service without the system's own pairing when the profile says `RequireAuthentication` false.
- Underneath, both sides still agree on a temporary key. If only one side kept it, the next connection fails with
  `br-connection-key-missing`. Removing the device in BlueZ helps, if the person hasn't paired it.
- NetworkManager takes about 20 seconds to change networks.
