package com.ajkvpn.kh

/**
 * Khmer (ភាសាខ្មែរ) texts. Key = the English text exactly as written in the code, value = Khmer.
 * Style: short everyday Khmer, technical words (Server, Subscription, Clipboard, DNS ...) stay in English.
 * A text that is not listed here is shown in English. Keep %s / %d placeholders, in the same order.
 */
object KhmerStrings {
    val map: Map<String, String> = hashMapOf(
        "UDP transport" to
            "UDP",
        "For servers of the type UDP. Used from the next connect." to
            "សម្រាប់ Server ប្រភេទ UDP។ ប្រើពេលភ្ជាប់លើកក្រោយ។",
        "Port hopping" to
            "ប្តូរ Port",
        "Every packet" to
            "រាល់ Packet",
        "Every %d s" to
            "រាល់ %d វិនាទី",
        "Best on most networks" to
            "ល្អបំផុតសម្រាប់បណ្តាញភាគច្រើន",
        "One port, changed only when it stops working" to
            "Port តែមួយ ប្តូរតែពេលវាឈប់ដំណើរការ",
        "One port at a time" to
            "ម្តងមួយ Port",
        "Automatic" to
            "ស្វ័យប្រវត្តិ",
        "Measures the link by itself: fast and low ping" to
            "វាស់បណ្តាញដោយខ្លួនឯង៖ លឿន និង Ping ទាប",
        "Never faster than this" to
            "មិនលឿនជាងនេះទេ",
        "Finds the largest size the network takes" to
            "រកទំហំធំបំផុតដែលបណ្តាញទទួល",
        "Largest packet" to
            "Packet ធំបំផុត",
        "RCount (receive)" to
            "RCount (ទទួល)",
        "Speed control decides: fastest" to
            "ប្រព័ន្ធកំណត់ដោយខ្លួនឯង៖ លឿនបំផុត",
        "Packets in a row from the server, then a short pause and the next path" to
            "ចំនួន Packet ជាប់គ្នាពី Server រួចឈប់បន្តិច ហើយប្តូរផ្លូវ",
        "TCount (transmit)" to
            "TCount (បញ្ជូន)",
        "One on every path" to
            "មួយសម្រាប់រាល់ផ្លូវ",
        "Packets that keep the mobile network's NAT open" to
            "ចំនួន Packet ដើម្បីរក្សា NAT របស់បណ្តាញឱ្យនៅបើក",
        "Without any answer the app connects again" to
            "បើគ្មានចម្លើយ App នឹងភ្ជាប់ម្តងទៀត",
        "Larger packets when the network takes them" to
            "Packet ធំជាង ពេលបណ្តាញទទួល",
        "Small packets only (1228)" to
            "តែ Packet តូច (1228)",
        "Reset changes" to
            "កំណត់ឡើងវិញ",
        "Own values" to
            "តម្លៃកំណត់ដោយខ្លួនឯង",
        "Automatic · port hopping, speed, MTU" to
            "ស្វ័យប្រវត្តិ · ប្តូរ Port ល្បឿន MTU",
        "Obfuscation password" to
            "លេខសម្ងាត់ Obfuscation",
        "from your server" to
            "ពី Server របស់អ្នក",
        "Special themes" to
            "រូបរាងពិសេស",
        "Colours" to
            "ពណ៌",
        "Moving effects" to
            "ចលនា",
        "Snow, fireworks, lanterns and flowers. Turn off to save battery." to
            "ព្រិល កាំជ្រួច គោម និងផ្កា។ បិទដើម្បីសន្សំថ្ម។",
        "Wallpaper" to
            "ផ្ទាំងរូបភាព",
        "Your own picture behind the app. The Smart theme takes its colours from it." to
            "រូបភាពរបស់អ្នកនៅពីក្រោយ App។ Theme Smart យកពណ៌ពីរូបនោះ។",
        "No wallpaper" to
            "គ្មានផ្ទាំងរូបភាព",
        "Dim" to
            "ធ្វើឲ្យស្រអាប់",
        "Wallpaper set · Smart theme from its colours" to
            "បានដាក់ផ្ទាំងរូបភាព · Theme Smart តាមពណ៌រូប",
        "Could not use this image" to
            "មិនអាចប្រើរូបនេះបាន",
        "No app to pick an image" to
            "គ្មាន App សម្រាប់ជ្រើសរូបភាព",
        "Remove" to
            "ដកចេញ",
        // on / off from outside the app
        "Control Center button" to
            "ប៊ូតុងក្នុង Control Center",
        "Connect with one tap from the top panel" to
            "ចុចម្ដងតភ្ជាប់ភ្លាម ពីផ្ទាំងខាងលើ",
        "Swipe down, tap the pencil, drag AJK VPN up" to
            "អូសចុះក្រោម ចុចរូបខ្មៅដៃ រួចអូស AJK VPN ឡើងលើ",
        "Android 7 or newer. Here: use the notification or the widget" to
            "ត្រូវការ Android 7 ឡើងទៅ។ ទូរស័ព្ទនេះប្រើការជូនដំណឹង ឬ Widget",
        "Added to the Control Center" to
            "បានបន្ថែមទៅ Control Center",
        "Not added" to
            "មិនបានបន្ថែមទេ",
        "Connect button in notifications" to
            "ប៊ូតុងតភ្ជាប់ក្នុងការជូនដំណឹង",
        "Stays in the notifications while the VPN is off" to
            "បង្ហាញពេល VPN បិទ",
        "Connect button" to
            "ប៊ូតុងតភ្ជាប់",
        // main screen
        "Fast · Clean · Private" to
            "លឿន · ស្អាត · ឯកជន",
        "Not connected" to
            "មិនទាន់តភ្ជាប់",
        "Tap to connect" to
            "ចុចដើម្បីតភ្ជាប់",
        "Connecting…" to
            "កំពុងតភ្ជាប់…",
        "Connected" to
            "បានតភ្ជាប់",
        "Connected · %02d:%02d:%02d" to
            "បានតភ្ជាប់ · %02d:%02d:%02d",
        "Connection failed" to
            "តភ្ជាប់មិនបាន",
        "Disconnected" to
            "បានផ្ដាច់",
        "Servers" to
            "Server",
        "Add" to
            "បន្ថែម",
        "Test all" to
            "Test ទាំងអស់",
        "Test all latency" to
            "Test Ping ទាំងអស់",
        "Scan QR code" to
            "ស្កេន QR",
        "New group" to
            "Group ថ្មី",
        "Update subscription" to
            "Update Subscription",
        "Expand or hide servers" to
            "បង្ហាញ / លាក់ Server",
        "Updating…" to
            "កំពុង Update…",
        "No servers yet" to
            "មិនទាន់មាន Server",
        "Copy an ajk:// link and tap Paste, or add a server by hand." to
            "Copy link ajk:// រួចចុច Paste ឬបន្ថែម Server ដោយដៃ។",
        "Import from clipboard" to
            "នាំចូល Clipboard",
        "ajk:// link found in clipboard" to
            "មាន link ajk:// ក្នុង Clipboard",
        "Subscription URL found in clipboard" to
            "មាន Subscription ក្នុង Clipboard",
        "%d server links in clipboard" to
            "មាន %d Server ក្នុង Clipboard",
        "Import" to
            "នាំចូល",
        "No server selected" to
            "មិនទាន់ជ្រើស Server",
        "Loading servers…" to
            "កំពុងផ្ទុក…",
        "Import a server to start" to
            "នាំចូល Server ដើម្បីចាប់ផ្ដើម",
        "Tap a server, then connect" to
            "ជ្រើស Server រួចតភ្ជាប់",
        "Connecting to your server…" to
            "កំពុងភ្ជាប់ទៅ Server របស់អ្នក…",
        "Connecting to Cloudflare…" to
            "កំពុងភ្ជាប់ទៅ Cloudflare…",
        "Waiting for internet…" to
            "កំពុងរង់ចាំ Internet…",
        "Internet %d%% · %d kbps" to
            "Internet %d%% · %d kbps",
        "Connected 100%" to
            "បានភ្ជាប់ 100%",
        "No internet" to
            "គ្មាន Internet",
        "Cloudflare WARP is connected but no internet comes through. Turn it off in Settings or try another server" to
            "Cloudflare WARP បានភ្ជាប់ ប៉ុន្តែគ្មាន Internet។ សូមបិទវាក្នុង ការកំណត់ ឬសាក Server ផ្សេង",
        "Server not connected" to
            "ភ្ជាប់ទៅ Server មិនបាន",
        "Cloudflare not connected" to
            "ភ្ជាប់ទៅ Cloudflare មិនបាន",
        "Phone" to
            "ទូរស័ព្ទ",
        "Your server" to
            "Server",
        "Handshaking with server" to
            "កំពុងភ្ជាប់ទៅ Server",
        "Connect" to
            "តភ្ជាប់",
        "Disconnect" to
            "ផ្ដាច់",
        "Menu" to
            "ម៉ឺនុយ",
        "All" to
            "ទាំងអស់",
        "on" to
            "បើក",
        "1 server" to
            "1 Server",
        "%d servers" to
            "%d Server",
        "%s is empty" to
            "%s គ្មាន Server",
        "Pick servers to move into this group." to
            "ជ្រើស Server ដាក់ចូល Group នេះ។",
        "Add servers" to
            "បន្ថែម Server",
        "Expires %s · %s" to
            "ផុតកំណត់ %s · %s",
        "Expired %s · %s" to
            "ផុតកំណត់ហើយ %s · %s",
        "in %d days" to
            "នៅសល់ %d ថ្ងៃ",
        "tomorrow" to
            "ថ្ងៃស្អែក",
        "today" to
            "ថ្ងៃនេះ",
        "yesterday" to
            "ម្សិលមិញ",
        "%d days ago" to
            "%d ថ្ងៃមុន",
        "Renew it, then update the subscription" to
            "សូមបន្ត រួច Update Subscription",

        // menu
        "Device" to
            "ឧបករណ៍",
        "App" to
            "កម្មវិធី",
        "Theme" to
            "រូបរាង",
        "Settings" to
            "ការកំណត់",
        "Language" to
            "ភាសា",
        "Import subscription URL" to
            "នាំចូល Subscription",
        "Add server manually" to
            "បន្ថែម Server",
        "HWID copied" to
            "បានចម្លង HWID",
        "Check for update" to
            "ពិនិត្យ Update",
        "About" to
            "អំពី App",

        // toasts
        "VPN permission is required to connect" to
            "សូមអនុញ្ញាត VPN ដើម្បីតភ្ជាប់",
        "Checking for update…" to
            "កំពុងពិនិត្យ Update…",
        "You have the latest version" to
            "អ្នកប្រើ Version ថ្មីបំផុតហើយ",
        "Could not check for update" to
            "ពិនិត្យ Update មិនបាន",
        "App closed unexpectedly" to
            "App បានបិទដោយមានបញ្ហា",
        "Import from another app?" to
            "នាំចូលពី App ផ្សេង?",
        "Another app or web page wants to add VPN servers or a subscription to AJK VPN. Only continue if you trust the source." to
            "App ឬ Website ផ្សេង ចង់បន្ថែម Server ឬ Subscription ចូល AJK VPN។ បន្តតែពេលអ្នកទុកចិត្តប៉ុណ្ណោះ។",
        "Add a server first" to
            "សូមបន្ថែម Server ជាមុន",
        "Group %s created" to
            "បានបង្កើត Group %s",
        "Servers cannot be added to a subscription folder" to
            "មិនអាចបន្ថែម Server ចូល Subscription បានទេ",
        "1 server moved to %s" to
            "បានផ្លាស់ 1 Server ទៅ %s",
        "%d servers moved to %s" to
            "បានផ្លាស់ %d Server ទៅ %s",
        "Rename" to
            "ប្ដូរឈ្មោះ",
        "Delete group" to
            "លុប Group",
        "Delete subscription?" to
            "លុប Subscription?",
        "Folder “%s” is a subscription. Deleting it removes the subscription and its %s. This can’t be undone." to
            "«%s» ជា Subscription។ បើលុប នឹងបាត់ Subscription និង %s។ យកមកវិញមិនបានទេ។",
        "“%s” will be removed together with its %s and its folder. This can’t be undone." to
            "«%s» នឹងត្រូវលុប ព្រមទាំង %s និង Folder។ យកមកវិញមិនបានទេ។",
        "Subscription deleted" to
            "បានលុប Subscription",
        "Deleted group %s" to
            "បានលុប Group %s",
        "Undo" to
            "យកវិញ",
        "Subscription servers cannot be moved" to
            "Server ក្នុង Subscription ផ្លាស់មិនបានទេ",
        "Moved to %s" to
            "បានផ្លាស់ទៅ %s",
        "Removed from group" to
            "បានដកចេញពី Group",
        "Clipboard is empty — copy an ajk:// link or a subscription URL first" to
            "Clipboard ទទេ — សូម Copy link ajk:// ឬ Subscription ជាមុន",
        "Downloading subscription…" to
            "កំពុងទាញយក Subscription…",
        "Updating subscription…" to
            "កំពុង Update Subscription…",
        "Update successful" to "Update បានជោគជ័យ",
        "%d subscriptions" to "Subscription %d",
        "Subscription updated" to
            "បាន Update Subscription",
        "checking…" to
            "កំពុងពិនិត្យ…",
        "Server imported" to
            "បាននាំចូល Server",
        "%d servers imported" to
            "បាននាំចូល %d Server",
        "Already in your list" to
            "មានក្នុងបញ្ជីហើយ",
        "This link is locked to another device UUID (yours is in Settings)" to
            "Link នេះ Lock សម្រាប់ UUID ផ្សេង (UUID របស់អ្នកនៅក្នុង ការកំណត់)",
        "No valid ajk, vless or vmess link found" to
            "រកមិនឃើញ link ajk, vless ឬ vmess",
        "Edit" to
            "កែ",
        "Test latency" to
            "Test Ping",
        "Copy link" to
            "Copy link",
        "Copied to clipboard" to
            "បាន Copy",
        "Duplicate" to
            "ចម្លង",
        "Move to group" to
            "ផ្លាស់ទៅ Group",
        "Delete" to
            "លុប",
        "Disconnect before deleting this server" to
            "សូមផ្ដាច់ មុននឹងលុប Server នេះ",
        "Deleted %s" to
            "បានលុប %s",
        "Testing latency…" to
            "កំពុង Test Ping…",

        // server editor
        "Add server" to
            "បន្ថែម Server",
        "Edit server" to
            "កែ Server",
        "Name" to
            "ឈ្មោះ",
        "Address" to
            "Address (IP / Domain)",
        "Secret" to
            "Secret",
        "Security" to
            "សុវត្ថិភាព",
        "Server public key" to
            "Public Key របស់ Server",
        "64 hex characters (pubkey= in the link)" to
            "64 តួអក្សរ hex (pubkey= ក្នុង link)",
        "TLS server name" to
            "TLS server name",
        "Allow self-signed certificate" to
            "អនុញ្ញាត Self-signed Certificate",
        "Save" to
            "រក្សាទុក",
        "server IP (e.g. 203.0.113.10); a resolver can be set below" to
            "IP របស់ Server (ឧ. 203.0.113.10)",
        "server IP (dialled directly, e.g. 203.0.113.10)" to
            "IP របស់ Server (ឧ. 203.0.113.10)",
        "Username : password (optional)" to
            "Username : Password (មិនដាក់ក៏បាន)",
        "user:password  (empty = no login)" to
            "user:password  (ទទេ = គ្មាន Login)",
        "t.example.com (NS record points at your server)" to
            "t.example.com (NS ចង្អុលទៅ Server)",
        "local tag, e.g. 4pfmxecr (not a domain, no NS needed)" to
            "Tag ឧ. 4pfmxecr (មិនត្រូវការ NS)",
        "t.example.com (NS delegated)" to
            "t.example.com (បានផ្ទេរ NS)",
        "Custom DNS is on: enter host:port, e.g. 8.8.8.8:53 (VDNS also takes tls://host:853 or https://host/dns-query)" to
            "សូមបញ្ចូល DNS ជា host:port ឧ. 8.8.8.8:53 (VDNS ប្រើ tls:// ឬ https:// ក៏បាន)",
        "DNS transport requires security None" to
            "DNS ត្រូវជ្រើស Security = None",
        "Enter a valid DNS address" to
            "សូមបញ្ចូល DNS ឱ្យត្រឹមត្រូវ",

        // settings
        "On · custom DNS" to
            "បើក · Custom DNS",
        "Off · server DNS (V2RAY / SOCKS5: phone DNS)" to
            "បិទ · ប្រើ DNS របស់ Server",
        "Cloudflare WARP" to
            "Cloudflare WARP",
        "Off · websites see your server's IP" to
            "បិទ · គេហទំព័រឃើញ IP របស់ Server",
        "On · websites see a Cloudflare IP, higher ping. Cloudflare's terms apply" to
            "បើក · គេហទំព័រឃើញ IP របស់ Cloudflare, Ping ខ្ពស់ជាង។ តាមលក្ខខណ្ឌ Cloudflare",
        "Cloudflare WARP did not answer through this server. Turn it off in Settings or try another server" to
            "Cloudflare WARP មិនឆ្លើយតបតាម Server នេះ។ សូមបិទវាក្នុង ការកំណត់ ឬសាក Server ផ្សេង",
        "Share VPN over hotspot" to
            "ចែករំលែក VPN តាម Hotspot",
        "Off · hotspot devices do not use the VPN" to
            "បិទ · ឧបករណ៍ភ្ជាប់ Hotspot មិនប្រើ VPN",
        "On · turn on the hotspot to see the proxy address" to
            "បើក · បើក Hotspot ដើម្បីឃើញអាសយដ្ឋាន Proxy",
        "On the other device set Wi-Fi proxy: %s port %d" to
            "លើឧបករណ៍ផ្សេង ដាក់ Wi-Fi Proxy: %s Port %d",
        "On · hotspot devices are using the VPN" to
            "បើក · ឧបករណ៍ភ្ជាប់ Hotspot កំពុងប្រើ VPN",
        "On · nothing to set on the other device. Hotspot already on? Turn it off and on once" to
            "បើក · ឧបករណ៍ផ្សេងមិនបាច់ដាក់ Proxy ទេ។ បើ Hotspot បើករួចហើយ សូមបិទ រួចបើកម្តងទៀត",
        "Root mode" to
            "Root",
        "Off · for rooted phones (Magisk, KernelSU, APatch)" to
            "បិទ · សម្រាប់ទូរស័ព្ទ Root (Magisk, KernelSU, APatch)",
        "On · VPN stays on when the app is cleared, hotspot needs no proxy" to
            "បើក · Clear App ក៏ VPN មិនដាច់ · Hotspot មិនបាច់ដាក់ Proxy",
        "Asking for root…" to
            "កំពុងសុំ Root…",
        "No root · allow AJK VPN in Magisk / KernelSU, then try again" to
            "គ្មាន Root · សូមអនុញ្ញាត AJK VPN ក្នុង Magisk / KernelSU រួចសាកម្តងទៀត",
        "Local network skips the VPN" to
            "LAN មិនឆ្លងកាត់ VPN",
        "TCP algorithm the server uses towards your phone. BBR = best on lossy / mobile links." to
            "BBR ល្អបំផុតសម្រាប់ Internet ទូរស័ព្ទ",
        "TCP algorithm the server uses towards your phone. BBR = best on lossy / mobile links. BBR v2 = stability and congestion handling. BBR v3 = high speed, lower latency. v2 / v3 need a server kernel that has them; otherwise the server uses BBR." to
            "BBR ល្អសម្រាប់ Internet ទូរស័ព្ទ · BBR v2 = ស្ថិរភាព និងគ្រប់គ្រងការកកស្ទះ · BBR v3 = ល្បឿនលឿន ping ទាប (Server ត្រូវមាន kernel BBR v2 / v3 បើមិនមាន ប្រើ BBR)",
        "Default" to
            "លំនាំដើម",
        "Server's own setting" to
            "តាមការកំណត់របស់ Server",
        "Best on lossy / mobile links" to
            "ល្អបំផុតសម្រាប់ Internet ទូរស័ព្ទ",
        "Stability and congestion handling" to
            "ស្ថិរភាព និងគ្រប់គ្រងការកកស្ទះ",
        "High speed, lower latency" to
            "ល្បឿនលឿន ping ទាប",
        "Classic, steady on clean links" to
            "ធម្មតា ស្ថិរសម្រាប់ Internet ល្អ",
        "BBR v2 / v3 need a server kernel that has them; otherwise the server uses BBR." to
            "BBR v2 / v3 ត្រូវការ kernel Server ដែលមាន បើមិនមាន Server ប្រើ BBR",
        "Smart connect" to
            "តភ្ជាប់ឆ្លាតវៃ",
        "On · connects to the fastest working server, changes it when it stops" to
            "បើក · តភ្ជាប់ Server ដែលដើរ និងលឿនជាងគេ ប្ដូរស្វ័យប្រវត្តិពេល Server ឈប់ដើរ",
        "Off · connects to the server you select" to
            "បិទ · តភ្ជាប់ Server ដែលអ្នកជ្រើសរើស",
        "Finding the fastest server…" to
            "កំពុងរក Server លឿនជាងគេ…",
        "Restoring the internet…" to
            "កំពុងភ្ជាប់អ៊ីនធឺណិតឡើងវិញ…",
        "The server answers but gives no internet (user expired, limit reached or switched off?)" to
            "Server ឆ្លើយតប ប៉ុន្តែគ្មានអ៊ីនធឺណិត (គណនីផុតកំណត់ អស់ចំនួន ឬត្រូវបានបិទ?)",
        "No working server found" to
            "រកមិនឃើញ Server ដែលដើរ",
        "Instant repeat lookups, lower ping" to
            "បើក Website លឿន ping ទាប",
        "Faster connect, auto-recovery after network change" to
            "តភ្ជាប់លឿន ហើយភ្ជាប់វិញដោយស្វ័យប្រវត្តិ",
        "Connections are spread over this many tunnels. More = faster parallel downloads (100 Mbit/s+), fewer = lighter on weak mobile links. Servers without mux are detected and used the old way." to
            "ច្រើន = Download លឿន ។ តិច = ល្អសម្រាប់ Internet ខ្សោយ។",
        "HTTP/3 over XUDP; off = apps use TCP (often faster)" to
            "បិទ = App ប្រើ TCP (ច្រើនតែលឿនជាង)",
        "Cancel" to
            "បោះបង់",
        "Done" to
            "រួចរាល់",
        "Light" to
            "ភ្លើង",

        // share
        "Share server" to
            "Share Server",
        "QR code of this server" to
            "QR របស់ Server នេះ",
        "Share QR image" to
            "Share រូប QR",
        "This link is too long for a QR code. Use Copy link." to
            "Link វែងពេក មិនអាចធ្វើ QR បាន។ សូមប្រើ Copy link។",
        "Min" to
            "នាទី",
        "Hour" to
            "ម៉ោង",
        "Day" to
            "ថ្ងៃ",
        "Month" to
            "ខែ",
        "Lock" to
            "Lock",
        "Receiver sees only name, expiry date and UID" to
            "អ្នកទទួលឃើញតែ ឈ្មោះ ថ្ងៃផុតកំណត់ និង UID",
        "Only this device UUID can import (off = any device)" to
            "ប្រើបានតែ UUID នេះ (បិទ = ប្រើបានទាំងអស់)",
        "Expire date" to
            "ថ្ងៃផុតកំណត់",
        "Link stops working after the time you set" to
            "ផុតពេល Link ប្រើលែងបាន",
        "Close" to
            "បិទ",
        "Share…" to
            "Share…",
        "AJK server" to
            "AJK Server",
        "Share QR code" to
            "Share QR",
        "Could not share the QR image" to
            "Share QR មិនបាន",

        // subscriptions
        "Import subscription" to
            "នាំចូល Subscription",
        "Paste the subscription URL from your provider. The folder name is taken from the subscription automatically." to
            "Paste link Subscription ពីអ្នកផ្ដល់សេវា។ ឈ្មោះ Folder ដាក់ដោយស្វ័យប្រវត្តិ។",
        "For panels with their own HTTPS certificate. It is pinned on first use." to
            "សម្រាប់ Panel ដែលប្រើ Certificate ខ្លួនឯង។",
        "never updated" to
            "មិនទាន់ Update",
        "updated %s" to
            "Update %s",
        "Saved subscriptions" to
            "Subscription ដែលបានរក្សាទុក",
        "Clipboard has no https:// URL" to
            "Clipboard គ្មាន link https://",
        "Enter a valid https:// subscription URL" to
            "សូមបញ្ចូល link https:// ឱ្យត្រឹមត្រូវ",
        "Enter a valid https:// subscription URL (plain http:// is not allowed)" to
            "សូមបញ្ចូល link https:// (មិនអនុញ្ញាត http://)",
        "Downloading…" to
            "កំពុងទាញយក…",
        "Adding…" to
            "កំពុងបន្ថែម…",

        // groups
        "Folders keep your servers tidy" to
            "Group ជួយរៀបចំ Server",
        "Rename group" to
            "ប្ដូរឈ្មោះ Group",
        "Group name" to
            "ឈ្មោះ Group",
        "Create" to
            "បង្កើត",
        "Enter a group name" to
            "សូមដាក់ឈ្មោះ Group",
        "That group already exists" to
            "មាន Group នេះហើយ",
        "No group" to
            "គ្មាន Group",
        "New group…" to
            "Group ថ្មី…",
        "Add to %s" to
            "បន្ថែមចូល %s",
        "No server can be moved here." to
            "គ្មាន Server អាចផ្លាស់មកទីនេះទេ។",
        "Tick the servers to move here" to
            "ធីក Server ដែលចង់ផ្លាស់មក",
        "Select all" to
            "ជ្រើសទាំងអស់",
        "Clear" to
            "សម្អាត",
        "Move" to
            "ផ្លាស់ទី",
        "Move %d" to
            "ផ្លាស់ទី %d",
        "Locked" to
            "Locked",
        "Tick at least one server" to
            "សូមធីក Server យ៉ាងតិច 1",

        // about
        "Version %s" to
            "Version %s",
        "AJK VPN is a fast, clean and private VPN built on the AJK protocol. It tunnels your whole device through your own AJK server over WebSocket, XHTTP or DNS transports, with optional TLS, HTTP proxy and payload.\n\n• One tap connect, live server switching and latency tests\n• Import servers from ajk:// links, the clipboard or a subscription URL\n• Groups to keep servers organised, 13 themes\n• Locked links with an expiry date and device (HWID) binding\n• No ads and no analytics or tracking SDKs; secrets are encrypted on your device" to
            "AJK VPN ជា VPN ដែលលឿន ស្អាត និងឯកជន បង្កើតលើពិធីការ AJK។ វាបញ្ជូនអ៊ីនធឺណិតរបស់ឧបករណ៍ទាំងមូលតាម Server AJK របស់អ្នក ដោយប្រើ WebSocket, XHTTP ឬ DNS ព្រមទាំងអាចប្រើ TLS, Proxy HTTP និង payload។\n\n• តភ្ជាប់ដោយចុចម្ដង ប្ដូរ Server ភ្លាមៗ និងវាស់ល្បឿនឆ្លើយតប\n• នាំចូល Server ពី link ajk:// Clipboard ឬ link Subscription\n• Group សម្រាប់រៀបចំ Server និងពណ៌ ១៣ ប្រភេទ\n• link ចាក់សោ មានថ្ងៃផុតកំណត់ និងចងភ្ជាប់ឧបករណ៍ (HWID)\n• គ្មានការផ្សាយពាណិជ្ជកម្ម ឬការតាមដាន; លេខសម្ងាត់ត្រូវបាន Encrypt លើឧបករណ៍របស់អ្នក",
        "Cannot open link" to
            "បើក link មិនបាន",
        "Link is not set" to
            "មិនទាន់កំណត់ link",
        "%s link is not set yet" to
            "មិនទាន់កំណត់ link %s",
        "Join us on Telegram channel" to
            "ចូលរួម Telegram Channel",
        "News, updates and support" to
            "ព័ត៌មាន Update និងជំនួយ",
        "Website" to
            "Website",
        "Visit our website" to
            "ចូលមើល Website",
        "Privacy Policy" to
            "Privacy Policy",
        "How AJK VPN handles your data" to
            "AJK VPN ប្រើទិន្នន័យរបស់អ្នកយ៉ាងដូចម្ដេច",
        "Data & security" to
            "ទិន្នន័យ និងសុវត្ថិភាព",
        "What is sent to servers, encryption, kill switch" to
            "អ្វីដែលផ្ញើទៅ Server ការ Encrypt និង kill switch",
        "VPN data disclosure" to
            "ការបង្ហាញអំពីទិន្នន័យ VPN",
        "Read the notice shown before the first connection" to
            "អានសេចក្ដីជូនដំណឹងដែលបង្ហាញមុនតភ្ជាប់លើកដំបូង",
        "Saved" to
            "បានរក្សាទុក",
        "Saved · reconnect to apply" to
            "បានរក្សាទុក · សូមតភ្ជាប់ឡើងវិញដើម្បីអនុវត្ត",
        "Contact & support" to
            "ទំនាក់ទំនង និងជំនួយ",
        "Telegram channel" to
            "Telegram Channel",
        "Developer docs" to
            "Developer docs",
        "Own PHP script, HWID limit, expiry, expired text, lock encryption" to
            "ស្គ្រីប PHP ផ្ទាល់ខ្លួន ដែនកំណត់ HWID ថ្ងៃផុតកំណត់ និងការ Encrypt",
        "Subscription docs" to
            "Subscription docs",
        "Copy" to
            "ចម្លង",
        "Copied" to
            "បានចម្លង",
        "Subscription docs are not available." to
            "មិនមាន File អំពី Subscription ទេ។",

        // disclosure
        "Before you connect" to
            "មុនពេលអ្នកតភ្ជាប់",
        "• AJK VPN uses Android's VPN service to send the internet traffic of all your apps to the server you choose." to
            "• AJK VPN ប្រើសេវា VPN របស់ Android ដើម្បីបញ្ជូនអ៊ីនធឺណិតនៃ App ទាំងអស់ ទៅ Server ដែលអ្នកជ្រើស។",
        "• That server's operator can see the addresses you open, your DNS lookups and your IP. It also gets your device ID and device name." to
            "• អ្នកគ្រប់គ្រង Server អាចឃើញអាសយដ្ឋានដែលអ្នកបើក DNS និង IP របស់អ្នក ហើយទទួលបានលេខសម្គាល់ និងឈ្មោះឧបករណ៍។",
        "• No ads, no tracking, no logs uploaded." to
            "• គ្មានពាណិជ្ជកម្ម គ្មានការតាមដាន មិនបញ្ជូន Log។",
        "Why AJK VPN needs the VPN permission" to
            "ហេតុអ្វី AJK VPN ត្រូវការការអនុញ្ញាត VPN",
        "AJK VPN is a VPN app. To protect and route your connection it uses Android's VPN service, which lets the app create a device-wide network tunnel. Android will show its own VPN permission prompt next." to
            "AJK VPN ជា App VPN។ ដើម្បីការពារ និងបញ្ជូនការតភ្ជាប់របស់អ្នក វាប្រើសេវា VPN របស់ Android ដែលអនុញ្ញាតឱ្យ App បង្កើត Tunnel Network សម្រាប់ឧបករណ៍ទាំងមូល។ បន្ទាប់ពីនេះ Android នឹងបង្ហាញសំណើសុំការអនុញ្ញាត VPN របស់វា។",
        "Your traffic goes to the VPN server you choose" to
            "ចរាចរណ៍ទិន្នន័យរបស់អ្នកទៅកាន់ Server VPN ដែលអ្នកជ្រើសរើស",
        "While connected, the internet traffic of all apps on this device (except AJK VPN itself) is sent through an encrypted AJK tunnel to the server in your list. The operator of that server (your VPN provider, who may not be us) can see which addresses and ports you connect to and your DNS lookups, can see your public IP address, and can see the content of any connection that is not itself encrypted (for example plain http:// sites)." to
            "ពេលតភ្ជាប់ ចរាចរណ៍អ៊ីនធឺណិតរបស់ App ទាំងអស់លើឧបករណ៍នេះ (លើកលែង AJK VPN ខ្លួនឯង) ត្រូវបានផ្ញើតាម Tunnel AJK ដែល Encrypt ទៅកាន់ Server ក្នុងបញ្ជីរបស់អ្នក។ អ្នកគ្រប់គ្រង Server នោះ (អ្នកផ្ដល់ VPN របស់អ្នក ដែលប្រហែលមិនមែនជាយើង) អាចឃើញអាសយដ្ឋាន និងច្រកដែលអ្នកភ្ជាប់ទៅ និងការស្វែងរក DNS របស់អ្នក អាចឃើញអាសយដ្ឋាន IP សាធារណៈរបស់អ្នក ហើយអាចឃើញខ្លឹមសារនៃការតភ្ជាប់ណាដែលខ្លួនវាមិនបាន Encrypt (ឧទាហរណ៍ Website http:// ធម្មតា)។",
        "What is sent to the VPN server" to
            "អ្វីដែលត្រូវបានផ្ញើទៅ Server VPN",
        "• the destination address and port of every connection and DNS request\n• a random device ID (HWID, shown in the menu) and your device name (manufacturer, model, \"Android\")\n• your device's local network IP address\n• your connection timing and data volume (inherent to a VPN)\nIf you add a subscription URL, the app also contacts that address and sends the device ID, a public key, the Android and app version and the device model." to
            "• អាសយដ្ឋាន និងច្រកគោលដៅនៃគ្រប់ការតភ្ជាប់ និងសំណើ DNS\n• លេខសម្គាល់ឧបករណ៍ចៃដន្យ (HWID បង្ហាញក្នុងម៉ឺនុយ) និងឈ្មោះឧបករណ៍ (ក្រុមហ៊ុនផលិត ម៉ូដែល \"Android\")\n• អាសយដ្ឋាន IP Network ក្នុងស្រុករបស់ឧបករណ៍\n• ពេលវេលាតភ្ជាប់ និងបរិមាណទិន្នន័យ (ជាធម្មតារបស់ VPN)\nប្រសិនបើអ្នកបន្ថែម link Subscription App ក៏ទាក់ទងអាសយដ្ឋាននោះ ហើយផ្ញើលេខសម្គាល់ឧបករណ៍ សោសាធារណៈ Version Android និង Version App និងម៉ូដែលឧបករណ៍។",
        "Diagnostics" to
            "ការវិនិច្ឆ័យបញ្ហា",
        "AJK VPN has no analytics, advertising or crash-reporting service and does not upload logs. If the app crashes, an error report is kept on your device only and shown to you so you can choose to share it." to
            "AJK VPN គ្មានសេវាវិភាគ ផ្សាយពាណិជ្ជកម្ម ឬរាយការណ៍ពីការគាំង ហើយមិនបញ្ជូនកំណត់ហេតុទេ។ បើ App គាំង របាយការណ៍កំហុសត្រូវបានរក្សាទុកតែលើឧបករណ៍របស់អ្នក ហើយបង្ហាញឱ្យអ្នកសម្រេចថាចង់ចែករំលែកឬអត់។",
        "How to disconnect" to
            "របៀបផ្ដាច់",
        "Tap the power button in the app, or tap Disconnect in the VPN notification, or turn the VPN off in Android Settings > Network & internet > VPN. You can also read the full Privacy Policy any time under Menu > About." to
            "ចុចប៊ូតុងថាមពលក្នុង App ឬចុច «ផ្ដាច់» ក្នុងការជូនដំណឹង VPN ឬបិទ VPN ក្នុង Settings > Network & internet > VPN របស់ Android។ អ្នកក៏អាចអានគោលការណ៍ឯកជនភាពពេញលេញបានគ្រប់ពេលនៅ ម៉ឺនុយ > អំពី App។",
        "Read the full Privacy Policy" to
            "អានគោលការណ៍ឯកជនភាពពេញលេញ",
        "View all" to
            "មើលទាំងអស់",
        "Show less" to
            "បង្ហាញតិច",
        "I agree" to
            "យល់ព្រម",
        "What stays on your device" to
            "អ្វីដែលនៅលើឧបករណ៍របស់អ្នក",
        "Your server list, subscriptions, settings and this device's keys. Server secrets, subscription links and the device private key are encrypted with a key in the Android Keystore (Android 6+). Nothing is backed up to the cloud." to
            "បញ្ជី Server Subscription Settings និងសោរបស់ឧបករណ៍នេះ។ លេខសម្ងាត់ Server link Subscription និងសោឯកជនរបស់ឧបករណ៍ ត្រូវបាន Encrypt ដោយសោក្នុង Android Keystore (Android 6+)។ គ្មានអ្វីត្រូវបានបម្រុងទុកទៅ cloud ទេ។",
        "What leaves your device" to
            "អ្វីដែលចេញពីឧបករណ៍របស់អ្នក",
        "Only traffic you send while connected (to your chosen VPN server) and the subscription requests you set up. See \"Before you connect\" for the exact list. AJK VPN has no ads, analytics or tracking SDKs." to
            "មានតែចរាចរណ៍ដែលអ្នកផ្ញើពេលតភ្ជាប់ (ទៅ Server VPN ដែលអ្នកជ្រើស) និងសំណើ Subscription ដែលអ្នកបានកំណត់។ មើល «មុនពេលអ្នកតភ្ជាប់» សម្រាប់បញ្ជីពិតប្រាកដ។ AJK VPN គ្មានការផ្សាយពាណិជ្ជកម្ម ការវិភាគ ឬ SDK តាមដានទេ។",
        "Encryption" to
            "ការ Encrypt",
        "Traffic to the server is protected with the AJK protocol (ChaCha20-Poly1305). With security \"TLS\" the connection also uses TLS with normal certificate and host-name checks. \"Allow self-signed certificate\" pins the certificate seen on first use; a changed certificate is refused. Subscription URLs must be https://." to
            "ចរាចរណ៍ទៅ Server ត្រូវបានការពារដោយពិធីការ AJK (ChaCha20-Poly1305)។ ពេលកំណត់សុវត្ថិភាព \"TLS\" ការតភ្ជាប់ប្រើ TLS ជាមួយការផ្ទៀងផ្ទាត់ Certificate និងឈ្មោះម៉ាស៊ីនតាមធម្មតា។ «អនុញ្ញាត Self-signed Certificate» ចងចាំ Certificate ដែលឃើញលើកដំបូង; Certificate ដែលផ្លាស់ប្ដូរនឹងត្រូវបដិសេធ។ link Subscription ត្រូវតែជា https://។",
        "IPv6 and DNS" to
            "IPv6 និង DNS",
        "IPv6 is blocked inside the VPN (no leaks; apps use IPv4). DNS requests go through the tunnel. If you switch the DNS option off in Settings, Android picks the DNS server itself." to
            "IPv6 ត្រូវបានបិទក្នុង VPN (មិនលេចធ្លាយ; App ប្រើ IPv4)។ សំណើ DNS ឆ្លងកាត់ Tunnel។ បើអ្នកបិទជម្រើស DNS ក្នុង Settings Android នឹងជ្រើសDNS Server ដោយខ្លួនឯង។",
        "Kill switch" to
            "Kill switch (ផ្ដាច់អ៊ីនធឺណិតពេល VPN ដាច់)",
        "Use Android's Always-on VPN with \"Block connections without VPN\" for a system-level kill switch." to
            "ប្រើ Always-on VPN របស់ Android ជាមួយ \"Block connections without VPN\" ដើម្បីបាន kill switch កម្រិតប្រព័ន្ធ។",
        "Open Android VPN settings" to
            "បើក Settings VPN របស់ Android",
        "Cannot open VPN settings" to
            "បើក Settings VPN មិនបាន",

        // QR scanner
        "Camera permission is off.\nYou can still choose a QR image." to
            "មិនបានអនុញ្ញាតកាមេរ៉ា។\nអ្នកនៅតែអាចជ្រើសរូប QR បាន។",
        "The camera could not be opened.\nChoose a QR image instead." to
            "បើកកាមេរ៉ាមិនបាន។\nសូមជ្រើសរូប QR ជំនួសវិញ។",
        "Put the QR code inside the square" to
            "ដាក់កូដ QR ក្នុងប្រអប់ការ៉េ",
        "Open app settings" to
            "បើក ការកំណត់ របស់ App",
        "Choose image" to
            "ជ្រើសរូបភាព",
        "Light on" to
            "ភ្លើងបើក",
        "Reading image…" to
            "កំពុងអានរូបភាព…",
        "No QR code found in that image" to
            "រកមិនឃើញកូដ QR ក្នុងរូបនោះ",

        // app update
        "New version available" to
            "មាន Version ថ្មី",
        "Download finished. Tap Install." to
            "ទាញយករួចរាល់។ ចុច «ដំឡើង»។",
        "Download finished. Tap Install, then allow AJK VPN to install apps." to
            "ទាញយករួចរាល់។ ចុច «ដំឡើង» រួចអនុញ្ញាតឱ្យ AJK VPN ដំឡើង App។",
        "Keep the app open while it downloads." to
            "សូមបើក App ទុក ពេលកំពុងទាញយក។",
        "Hide" to
            "លាក់",
        "Please wait…" to
            "សូមរង់ចាំ…",
        "Ready to install" to
            "រួចរាល់ សម្រាប់ដំឡើង",
        "Restart and install" to
            "បើកឡើងវិញ និងដំឡើង",
        "What's new" to
            "អ្វីដែលថ្មី",
        "See what's new on Google Play" to
            "មើលអ្វីដែលថ្មីនៅលើ Google Play",
        "Safe update from Google Play" to
            "Update សុវត្ថិភាពពី Google Play",
        "This update is required to continue." to
            "ត្រូវ Update ដើម្បីបន្តប្រើ។",
        "You can keep using the app while it downloads." to
            "អ្នកអាចប្រើ App បន្ត ពេលកំពុងទាញយក។",
        "The app closes for a moment and opens again." to
            "App នឹងបិទបន្តិច រួចបើកឡើងវិញ។",
        "The VPN disconnects during the install. Connect again afterwards." to
            "VPN នឹងផ្ដាច់ ពេលដំឡើង។ សូមតភ្ជាប់ម្ដងទៀតក្រោយដំឡើង។",
        "Could not open Google Play" to
            "បើក Google Play មិនបាន",
        "Google Play did not answer. Check your internet and try again." to
            "Google Play មិនឆ្លើយតប។ សូមពិនិត្យអ៊ីនធឺណិត រួចព្យាយាមម្ដងទៀត។",
        "Google Play could not start the update. Try again." to
            "Google Play ចាប់ផ្ដើម Update មិនបាន។ សូមព្យាយាមម្ដងទៀត។",
        "Google Play could not finish the update. Try again." to
            "Google Play បញ្ចប់ Update មិនបាន។ សូមព្យាយាមម្ដងទៀត។",
        "Later" to
            "ពេលក្រោយ",
        "Install" to
            "ដំឡើង",
        "Try again" to
            "ព្យាយាមម្ដងទៀត",
        "Update now" to
            "Update ឥឡូវ",
        "Turn on \"Allow from this source\", then come back" to
            "បើក «Allow from this source» រួចត្រឡប់មកវិញ",
        "Allow app installs for AJK VPN in Settings" to
            "សូមអនុញ្ញាតឱ្យ AJK VPN ដំឡើង App ក្នុង Settings",
        "Could not open the installer" to
            "បើក App ដំឡើងមិនបាន",
        "Download failed. Check your internet and try again." to
            "ទាញយកបរាជ័យ។ សូមពិនិត្យអ៊ីនធឺណិត រួចព្យាយាមម្ដងទៀត។",
        "The downloaded file is not a valid APK." to
            "File ដែលទាញយកមិនមែនជា APK ត្រឹមត្រូវ។",
        "The downloaded APK is a different app." to
            "APK ដែលទាញយកជា App ផ្សេង។",
        "The APK on the server is not newer than your version." to
            "APK លើ Server មិនថ្មីជាង Version របស់អ្នក។",
        "The APK is signed with a different key, so it cannot update this app." to
            "APK ចុះហត្ថលេខាដោយសោផ្សេង ដូច្នេះមិនអាច Update App នេះបានទេ។",
        "Update file is too big" to
            "File Version ថ្មីធំពេក",
        "Download was cut off" to
            "ការទាញយកត្រូវបានកាត់ផ្ដាច់",
        "Could not save the file" to
            "រក្សាទុក File មិនបាន",

        // notification + errors
        "VPN status" to
            "ស្ថានភាព VPN",
        "Server not found" to
            "រកមិនឃើញ Server",
        "Open AJK VPN and accept the VPN data disclosure first" to
            "សូមបើក AJK VPN ហើយយល់ព្រមលើការបង្ហាញអំពីទិន្នន័យ VPN ជាមុនសិន",
        "VPN permission has not been granted" to
            "មិនទាន់ផ្ដល់ការអនុញ្ញាត VPN",
        "VPN permission was revoked" to
            "ការអនុញ្ញាត VPN ត្រូវបានដកវិញ",
        "App signature could not be verified" to
            "មិនអាចផ្ទៀងផ្ទាត់ហត្ថលេខា App បានទេ",
        "Subscription expired - renew it, then update the subscription" to
            "Subscription បានផុតកំណត់ - សូមបន្ត រួច Update Subscription",
        "This server has expired" to
            "Server នេះបានផុតកំណត់",
        "This server is locked to another device" to
            "Server នេះចាក់សោសម្រាប់ឧបករណ៍ផ្សេង",
        "Cannot resolve server address" to
            "រកអាសយដ្ឋាន Server មិនឃើញ",
        "Server refused the connection (check address and port)" to
            "Server បដិសេធការតភ្ជាប់ (សូមពិនិត្យអាសយដ្ឋាន និងច្រក)",
        "Server refused the connection" to
            "Server បដិសេធការតភ្ជាប់",
        "Server timed out" to
            "Server ឆ្លើយតបយឺតពេក",
        "Server did not answer in time" to
            "Server មិនឆ្លើយតបទាន់ពេល",
        "cannot find the server, DNS lookup failed" to
            "រក Server មិនឃើញ ការស្វែងរក DNS បរាជ័យ",
        "Cannot find the server, DNS lookup failed" to
            "រក Server មិនឃើញ ការស្វែងរក DNS បរាជ័យ",
        "no network route to the server" to
            "គ្មានផ្លូវ Network ទៅ Server",
        "No network route to the server" to
            "គ្មានផ្លូវ Network ទៅ Server",
        "server refused the connection" to
            "Server បដិសេធការតភ្ជាប់",
        "connection was reset" to
            "ការតភ្ជាប់ត្រូវបានកាត់ផ្ដាច់",
        "Connection was reset" to
            "ការតភ្ជាប់ត្រូវបានកាត់ផ្ដាច់",
        "secure (TLS) handshake failed" to
            "ការតភ្ជាប់សុវត្ថិភាព (TLS) បរាជ័យ",
        "Secure (TLS) handshake failed" to
            "ការតភ្ជាប់សុវត្ថិភាព (TLS) បរាជ័យ",
        "timed out" to
            "អស់ពេល",
        "Timed out" to
            "អស់ពេល",
        "network permission denied" to
            "ការអនុញ្ញាត Network ត្រូវបានបដិសេធ",
        "Download failed" to
            "ទាញយកបរាជ័យ",
        "Nothing to add" to
            "គ្មានអ្វីត្រូវបន្ថែម",
        "No ajk:// links in this subscription" to
            "Subscription នេះគ្មាន link ajk://",
        "These links are locked to another device HWID" to
            "link ទាំងនេះចាក់សោសម្រាប់ HWID ឧបករណ៍ផ្សេង",
        "No valid server in this subscription" to
            "Subscription នេះគ្មាន Server ត្រឹមត្រូវ",
        "Subscription is too large" to
            "Subscription ធំពេក",
        "The server's certificate changed — it may not be your server" to
            "Certificate របស់ Server បានផ្លាស់ប្ដូរ — ប្រហែលមិនមែនជា Server របស់អ្នក",
        "Certificate not trusted (self-signed server). Turn on “Allow self-signed certificate”." to
            "Certificate មិនគួរឱ្យទុកចិត្ត។ សូមបើក «អនុញ្ញាត Self-signed Certificate»។",
        "Subscription expired" to
            "Subscription បានផុតកំណត់",
        "1 server imported" to
            "បាននាំចូល 1 Server",
        "expires %s" to
            "ផុតកំណត់ %s",
        "encrypted" to
            "បាន Encrypt",
        "Server says: %s" to
            "Server ប្រាប់ថា៖ %s",
        "Server answered %s" to
            "Server ឆ្លើយតប %s",
        "Could not create VPN interface: %s" to
            "មិនអាចបង្កើត VPN interface៖ %s"
    )

    /** Theme picker names. */
    val themes: Map<String, String> = mapOf(
        "Smart" to "ឆ្លាតវៃ (តាមរូប)",
        "Day" to "ថ្ងៃ",
        "Night" to "យប់",
        "Christmas" to "បុណ្យណូអែល",
        "New Year" to "ឆ្នាំថ្មីសកល",
        "Chinese New Year" to "ចូលឆ្នាំចិន",
        "Khmer New Year" to "ចូលឆ្នាំខ្មែរ",
        "Water Festival" to "បុណ្យអុំទូក",
        "Midnight" to "យប់ជ្រៅ",
        "Ocean" to "សមុទ្រ",
        "Sunset" to "ថ្ងៃលិច",
        "Forest" to "ព្រៃបៃតង",
        "Rose" to "ផ្កាកុលាប",
        "Aurora" to "ពន្លឺរស្មី",
        "Lavender" to "ស្វាយខ្ចី",
        "AMOLED" to "ខ្មៅងងឹត",
        "Slate" to "ប្រផេះ",
        "Light" to "ភ្លឺ",
        "Cloud" to "ពពក",
        "Peach" to "ទឹកក្រូច",
        "Mint" to "ជីអង្កាម"
    )
}
