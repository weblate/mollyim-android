# Proxy-aware DNS policy

Scope: app networking when using direct connections or an explicitly selected SOCKS5/Orbot proxy. This records the existing policy, keeping the Molly behavior adopted in Collie. It is not a claim that every Android process, DNS library, or call transport has been tested.

## Tor via Orbot

Start Orbot and confirm its SOCKS listener is running on `localhost:9050` before using this preset. For a different port, select **SOCKS5** and enter the host and port yourself. This also applies if an older Orbot version previously reported a custom port automatically.

Collie verifies the installed Orbot package against its signing certificate pins. On versions with a legacy start receiver, Collie sends one explicit start request without requesting a reply. A missing or untrusted installation leaves a saved Orbot choice blocked. The preset does not switch to a direct connection if the listener is unavailable.

The package check cannot identify the process listening on the local port or confirm a Tor connection. Another local listener could receive SOCKS requests and destination metadata. Keep the route independent of incoming broadcasts when merging upstream changes. `OrbotHelperDetectionTest` checks that startup registers no status receiver and `NetworkManagerProxyPolicyTest` checks that only the manual SOCKS5 choice uses a configured custom port.

## Separate the network stacks

| Path | Existing policy |
| --- | --- |
| Native libsignal-net (`ProxyConfig.resolve`) | Explicit user SOCKS has authority over an optional system proxy and is represented by the `socks5h` scheme. A system SOCKS proxy uses `socks5`. These are the native proxy scheme choices; they are not DoH provider choices. Rejecting a user proxy must not clear it to allow direct traffic (see `LibSignalProxyPolicyTest`); the optional system route retains its existing fallback behavior. |
| OkHttp (`SignalServiceNetworkAccess`, `Networking.dns`) | Without selected SOCKS, look up via system DNS, falling back to Cloudflare then Quad9 DoH. With selected SOCKS, try Cloudflare then Quad9 DoH through the shared proxy-aware socket factory, with no local/system DNS fallback. The selector avoids chaining another system proxy. |
| Calls (`WebRtcUtil.getProxyInfo`) | Pass the configured SOCKS proxy to the RingRTC peer connection. Native call media and its resolution behavior are separate from the two policies above; the tests here do not establish call routing. |

Retain the existing numeric DoH endpoints (Cloudflare `1.1.1.1`, Quad9 `9.9.9.9`). They are not user-selected DNS-provider settings. The provider sees the hostname being resolved; this policy is not an anonymity guarantee. An explicit proxy whose address is unavailable remains a selected route: socket setup refuses it rather than using direct networking. Disabled networking refuses lookups before calling any resolver. A lookup after a route change uses the updated selection; in-flight requests and connection-pool lifecycle are not verified by this fixture.

`DohClient` retains its existing HTTP-client redirect/retry defaults. Barkup's separate generation-scoped DNS implementation deliberately disables redirects and retries; changing ordinary DoH transport defaults is a separate behavior decision, not needed for matching the resolver selection policy. A configured proxy's own reachability/name resolution and traffic from other apps, system services or alternative libraries are outside this verification.

## Evidence

- `core/network/src/test/java/org/signal/network/config/ProxyConfigTest.kt` covers explicit-user versus system SOCKS scheme selection, independently of DoH.
- `app/src/test/java/org/thoughtcrime/securesms/net/DnsProxyAwareTest.kt` passes recording DNS fixtures to the production resolver-selection class, using only synthetic hostnames and addresses. It asserts exact lookup order, short circuiting, provider failures, exhaustion without system fallback, current route selection, and disabled networking. It also verifies the ordinary DoH client's socket factory/selector bindings and exercises the unavailable-proxy socket guard without opening a connection. The socket-failure fixture substitutes the failure for the downstream network operation.
- `MollyProxyFailClosedTest` and `LibSignalProxyPolicyTest` cover the existing socket/proxy setup failures.

These are controlled resolver and policy traces, not packet captures or a reproduced leak, and do not contact external DNS endpoints. An end-to-end physical-device trace of DoH, native libsignal and RingRTC remains distinct acceptance work.
