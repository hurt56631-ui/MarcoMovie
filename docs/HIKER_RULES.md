# Hiker movie rule compatibility (Android TV)

Experimental support for user-supplied, unencrypted Hiker movie rules. Import a JSON rule, an array of rules, or a `home_rule` / `home_rule_v2` Base64 share string through the existing configuration import dialog or local JSON file. HTTP(S) `home_rule_url` / `home_sub` shares are normalized to ordinary subscription URLs. No import-time JavaScript is executed.

The adapter maps homepage, category, search, detail and episode data to the existing SourceEngine interface. It reuses the bounded per-source QuickJS host and HTML selectors, supports common static selectors, JS setResult/setHomeResult/setSearchResult, inline hiker://page dependencies, $.rule/$.lazyRule, simple URL templates and HTTP GET/POST. Playback is resolved when selected. This is not a full Hiker browser or mini-program runtime. It does not support cloud import scripts, other installed mini-programs, filesystem access, external require, X5/WebView sniffing, arbitrary page layouts, encrypted rules or cross-rule dependencies. Use only trusted, authorized rules and media. No rules or media are included.

Regression fixture: `node scripts/test_hiker_host.js` (synthetic endpoints; no network). Android Java compilation and device validation are required before release.
