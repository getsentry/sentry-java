package io.sentry.android.core

import com.google.common.truth.Truth.assertThat
import kotlin.test.Test
import org.mozilla.javascript.Context
import org.mozilla.javascript.ScriptableObject

class WebViewTracePropagationScriptTest {

  private data class Meta(val name: String, val content: String)

  private data class Result(val metas: List<Meta>, val pwned: Boolean)

  private fun runInjection(
    script: String,
    hostname: String,
    existing: List<Meta> = emptyList(),
    mainFrame: Boolean = true,
  ): Result = runInjections(listOf(script), hostname, existing, mainFrame)

  /**
   * Runs one or more injection scripts in order against a minimal fake DOM, like the React Native
   * SDK tests do, and returns the meta tags present afterwards. A breakout payload would set
   * `window.__pwned`.
   */
  private fun runInjections(
    scripts: List<String>,
    hostname: String,
    existing: List<Meta> = emptyList(),
    mainFrame: Boolean = true,
  ): Result {
    val cx = Context.enter()
    try {
      cx.languageVersion = Context.VERSION_ES6
      val scope = cx.initStandardObjects()
      ScriptableObject.putProperty(scope, "HOST", hostname)
      ScriptableObject.putProperty(scope, "MAIN_FRAME", mainFrame)
      cx.evaluateString(
        scope,
        """
        var metas = [];
        function makeMeta() {
          return {
            attrs: {},
            parentNode: null,
            setAttribute: function(k, v) { this.attrs[k] = String(v); },
            getAttribute: function(k) { return k in this.attrs ? this.attrs[k] : null; },
            hasAttribute: function(k) { return k in this.attrs; },
            remove: function() { if (this.parentNode) this.parentNode.removeChild(this); }
          };
        }
        function matchesAttr(el, expr) {
          var eq = expr.indexOf('=');
          if (eq === -1) return el.hasAttribute(expr);
          var key = expr.slice(0, eq);
          var val = expr.slice(eq + 1).replace(/^["']|["']$/g, '');
          return el.getAttribute(key) === val;
        }
        function matchesSelector(el, selector) {
          if (selector.indexOf('meta') !== 0) return false;
          var rest = selector.slice(4);
          var notRe = /:not\(\[([^\]]+)\]\)/g;
          var m;
          while ((m = notRe.exec(rest)) !== null) {
            if (matchesAttr(el, m[1])) return false;
          }
          rest = rest.replace(notRe, '');
          var attrRe = /\[([^\]]+)\]/g;
          while ((m = attrRe.exec(rest)) !== null) {
            if (!matchesAttr(el, m[1])) return false;
          }
          return true;
        }
        var head = {
          appendChild: function(el) {
            el.parentNode = head;
            metas.push(el);
            return el;
          },
          removeChild: function(el) {
            var idx = metas.indexOf(el);
            if (idx !== -1) {
              metas.splice(idx, 1);
              el.parentNode = null;
            }
            return el;
          }
        };
        var document = {
          head: head,
          documentElement: head,
          createElement: function() { return makeMeta(); },
          querySelector: function(selector) {
            for (var i = 0; i < metas.length; i++) {
              if (matchesSelector(metas[i], selector)) return metas[i];
            }
            return null;
          }
        };
        var window = { location: { hostname: HOST } };
        window.top = MAIN_FRAME ? window : {};
        """
          .trimIndent(),
        "harness",
        1,
        null,
      )
      for (meta in existing) {
        cx.evaluateString(
          scope,
          "var m = makeMeta();" +
            "m.setAttribute('name', ${WebViewTracePropagationScript.toJsStringLiteral(meta.name)});" +
            "m.setAttribute('content', ${WebViewTracePropagationScript.toJsStringLiteral(meta.content)});" +
            "head.appendChild(m);",
          "existing",
          1,
          null,
        )
      }

      scripts.forEachIndexed { index, script ->
        cx.evaluateString(scope, script, "injection-$index", 1, null)
      }

      val count = Context.toNumber(cx.evaluateString(scope, "metas.length", "count", 1, null))
      val metas =
        (0 until count.toInt()).map { i ->
          Meta(
            Context.toString(
              cx.evaluateString(scope, "metas[$i].getAttribute('name')", "name", 1, null),
            ),
            Context.toString(
              cx.evaluateString(scope, "metas[$i].getAttribute('content')", "content", 1, null),
            ),
          )
        }
      val pwned =
        Context.toBoolean(
          cx.evaluateString(
            scope,
            "window.__pwned === 1 || typeof __pwned !== 'undefined'",
            "pwned",
            1,
            null,
          ),
        )
      return Result(metas, pwned)
    } finally {
      Context.exit()
    }
  }

  private fun script(
    allowedHosts: List<String> = listOf("example.com"),
    sentryTrace: String = SENTRY_TRACE,
    baggage: String? = BAGGAGE,
  ): String =
    WebViewTracePropagationScript.build(
      WebViewTracePropagationScript.normalizeHosts(allowedHosts),
      sentryTrace,
      baggage,
    )

  @Test
  fun `injects sentry-trace and baggage meta tags on an allowed host`() {
    val result = runInjection(script(), "example.com")

    assertThat(result.metas)
      .containsExactly(Meta("sentry-trace", SENTRY_TRACE), Meta("baggage", BAGGAGE))
      .inOrder()
  }

  @Test
  fun `injects on a subdomain of an allowed host`() {
    assertThat(runInjection(script(), "app.example.com").metas).hasSize(2)
  }

  @Test
  fun `matches allowed hosts case-insensitively`() {
    assertThat(runInjection(script(listOf("Example.COM")), "app.example.com").metas).hasSize(2)
  }

  @Test
  fun `does not inject on a host that is not allowed`() {
    assertThat(runInjection(script(), "evil.com").metas).isEmpty()
  }

  @Test
  fun `does not inject on a host that merely ends with an allowed host`() {
    assertThat(runInjection(script(), "notexample.com").metas).isEmpty()
  }

  @Test
  fun `does not inject into iframes`() {
    assertThat(runInjection(script(), "example.com", mainFrame = false).metas).isEmpty()
  }

  @Test
  fun `does not inject again when the page already has a sentry-trace meta tag`() {
    val existing = listOf(Meta("sentry-trace", "already-there"))

    val result = runInjection(script(), "example.com", existing)

    assertThat(result.metas).containsExactly(Meta("sentry-trace", "already-there"))
  }

  @Test
  fun `a later script replaces Sentry-written sentry-trace and baggage meta tags`() {
    val first = script(sentryTrace = SENTRY_TRACE, baggage = BAGGAGE)
    val second = script(sentryTrace = NEW_SENTRY_TRACE, baggage = NEW_BAGGAGE)

    val result = runInjections(listOf(first, second), "example.com")

    assertThat(result.metas)
      .containsExactly(Meta("sentry-trace", NEW_SENTRY_TRACE), Meta("baggage", NEW_BAGGAGE))
      .inOrder()
  }

  @Test
  fun `a later script without baggage removes a Sentry-written baggage meta tag`() {
    val first = script(sentryTrace = SENTRY_TRACE, baggage = BAGGAGE)
    val second = script(sentryTrace = NEW_SENTRY_TRACE, baggage = null)

    val result = runInjections(listOf(first, second), "example.com")

    assertThat(result.metas).containsExactly(Meta("sentry-trace", NEW_SENTRY_TRACE))
  }

  @Test
  fun `a later script adds baggage when an earlier Sentry script had none`() {
    val first = script(sentryTrace = SENTRY_TRACE, baggage = null)
    val second = script(sentryTrace = NEW_SENTRY_TRACE, baggage = NEW_BAGGAGE)

    val result = runInjections(listOf(first, second), "example.com")

    assertThat(result.metas)
      .containsExactly(Meta("sentry-trace", NEW_SENTRY_TRACE), Meta("baggage", NEW_BAGGAGE))
      .inOrder()
  }

  @Test
  fun `a later script keeps a page-written baggage meta tag when replacing Sentry tags`() {
    val existing = listOf(Meta("baggage", "vendor=keep"))
    val first = script(sentryTrace = SENTRY_TRACE, baggage = BAGGAGE)
    val second = script(sentryTrace = NEW_SENTRY_TRACE, baggage = null)

    val result = runInjections(listOf(first, second), "example.com", existing)

    assertThat(result.metas)
      .containsExactly(Meta("baggage", "vendor=keep"), Meta("sentry-trace", NEW_SENTRY_TRACE))
      .inOrder()
  }

  @Test
  fun `a later script still skips when the page already has a sentry-trace meta tag`() {
    val existing = listOf(Meta("sentry-trace", "already-there"))
    val first = script(sentryTrace = SENTRY_TRACE, baggage = BAGGAGE)
    val second = script(sentryTrace = NEW_SENTRY_TRACE, baggage = NEW_BAGGAGE)

    val result = runInjections(listOf(first, second), "example.com", existing)

    assertThat(result.metas).containsExactly(Meta("sentry-trace", "already-there"))
  }

  @Test
  fun `injects only sentry-trace when there is no baggage`() {
    val result = runInjection(script(baggage = null), "example.com")

    assertThat(result.metas).containsExactly(Meta("sentry-trace", SENTRY_TRACE))
  }

  @Test
  fun `normalizes allowedHosts entries`() {
    for (entry in
      listOf(
        "  example.com  ",
        "https://example.com",
        "example.com:8080",
        "example.com/some/path",
        "example.com.",
        "https://Example.com:443/x?y#z",
      )) {
      assertThat(WebViewTracePropagationScript.normalizeHost(entry)).isEqualTo("example.com")
      assertThat(runInjection(script(listOf(entry)), "example.com").metas).hasSize(2)
    }
  }

  @Test
  fun `normalizes a subdomain wildcard entry to the bare host`() {
    for (entry in listOf("*.example.com", "https://*.Example.com/x", "*.*.example.com")) {
      assertThat(WebViewTracePropagationScript.normalizeHost(entry)).isEqualTo("example.com")
    }
    assertThat(runInjection(script(listOf("*.example.com")), "app.example.com").metas).hasSize(2)
    assertThat(runInjection(script(listOf("*.example.com")), "example.com").metas).hasSize(2)
  }

  @Test
  fun `converts internationalized allowedHosts entries to punycode`() {
    assertThat(WebViewTracePropagationScript.normalizeHost("münchen.de"))
      .isEqualTo("xn--mnchen-3ya.de")
    assertThat(WebViewTracePropagationScript.normalizeHost("https://App.MÜNCHEN.de:8443/x"))
      .isEqualTo("app.xn--mnchen-3ya.de")
    // location.hostname is the punycode form, so the page matches the entry and its subdomains.
    assertThat(runInjection(script(listOf("münchen.de")), "xn--mnchen-3ya.de").metas).hasSize(2)
    assertThat(runInjection(script(listOf("münchen.de")), "app.xn--mnchen-3ya.de").metas).hasSize(2)
    assertThat(WebViewTracePropagationScript.originRules(listOf("münchen.de:8443")))
      .containsExactly("https://xn--mnchen-3ya.de:8443", "https://*.xn--mnchen-3ya.de:8443")
  }

  @Test
  fun `drops internationalized allowedHosts entries that cannot be converted`() {
    // A label longer than 63 characters is not a valid hostname.
    val tooLong = "ü".repeat(64) + ".de"

    assertThat(WebViewTracePropagationScript.normalizeHosts(listOf(tooLong, "example.com")))
      .containsExactly("example.com")
    assertThat(WebViewTracePropagationScript.originRules(listOf(tooLong))).isEmpty()
  }

  @Test
  fun `normalizes IPv6 allowedHosts entries to the bracketed hostname`() {
    for ((entry, hostname) in
      listOf(
        "::1" to "[::1]",
        "[::1]" to "[::1]",
        "[::1]:8080" to "[::1]",
        "2001:db8::1" to "[2001:db8::1]",
        "[2001:DB8::1]" to "[2001:db8::1]",
      )) {
      assertThat(WebViewTracePropagationScript.normalizeHost(entry)).isEqualTo(hostname)
      assertThat(runInjection(script(listOf(entry)), hostname).metas).hasSize(2)
    }
  }

  @Test
  fun `normalizeHosts drops blank entries and duplicates`() {
    val hosts =
      WebViewTracePropagationScript.normalizeHosts(
        listOf("   ", "", "example.com", "https://EXAMPLE.com/", "other.com"),
      )

    assertThat(hosts).containsExactly("example.com", "other.com").inOrder()
  }

  @Test
  fun `originRules allow each host and its subdomains over https`() {
    val rules = WebViewTracePropagationScript.originRules(listOf("example.com", "other.com"))

    assertThat(rules)
      .containsExactly(
        "https://example.com",
        "https://*.example.com",
        "https://other.com",
        "https://*.other.com",
      )
  }

  @Test
  fun `originRules do not add a subdomain wildcard to IP literals`() {
    val rules = WebViewTracePropagationScript.originRules(listOf("[::1]", "10.0.2.2"))

    assertThat(rules).containsExactly("https://[::1]", "https://10.0.2.2")
  }

  @Test
  fun `originRules keep a non-default port`() {
    val rules =
      WebViewTracePropagationScript.originRules(
        listOf("example.com:8443", "https://other.com:443/x", "[::1]:8080", "10.0.2.2:3000"),
      )

    assertThat(rules)
      .containsExactly(
        "https://example.com:8443",
        "https://*.example.com:8443",
        "https://other.com",
        "https://*.other.com",
        "https://[::1]:8080",
        "https://10.0.2.2:3000",
      )
  }

  @Test
  fun `originRules skip blank entries and treat unbracketed IPv6 as having no port`() {
    val rules = WebViewTracePropagationScript.originRules(listOf("  ", "2001:db8::1"))

    assertThat(rules).containsExactly("https://[2001:db8::1]")
  }

  @Test
  fun `stripTransactionFromBaggage removes sentry-transaction and keeps every other entry`() {
    val baggage =
      "sentry-trace_id=d4cda95b652f4a1592b449d5929fda1b,sentry-environment=prod," +
        "sentry-transaction=GET%20%2Fusers%2F123,sentry-sample_rate=1.0,othervendor=keepme"

    assertThat(WebViewTracePropagationScript.stripTransactionFromBaggage(baggage))
      .isEqualTo(
        "sentry-trace_id=d4cda95b652f4a1592b449d5929fda1b,sentry-environment=prod," +
          "sentry-sample_rate=1.0,othervendor=keepme",
      )
  }

  @Test
  fun `stripTransactionFromBaggage returns null when only sentry-transaction is left`() {
    assertThat(
        WebViewTracePropagationScript.stripTransactionFromBaggage(
          "sentry-transaction=GET%20%2Fusers%2F123",
        ),
      )
      .isNull()
    assertThat(WebViewTracePropagationScript.stripTransactionFromBaggage(null)).isNull()
  }

  @Test
  fun `neutralizes breakout payloads in the sentry-trace value`() {
    for (payload in BREAKOUT_PAYLOADS) {
      val result = runInjection(script(sentryTrace = payload), "example.com")

      assertThat(result.pwned).isFalse()
      assertThat(result.metas).contains(Meta("sentry-trace", payload))
    }
  }

  @Test
  fun `neutralizes breakout payloads in the baggage value`() {
    for (payload in BREAKOUT_PAYLOADS) {
      val result = runInjection(script(baggage = payload), "example.com")

      assertThat(result.pwned).isFalse()
      assertThat(result.metas).contains(Meta("baggage", payload))
    }
  }

  @Test
  fun `neutralizes breakout payloads in allowedHosts entries`() {
    for (payload in BREAKOUT_PAYLOADS) {
      val script =
        WebViewTracePropagationScript.build(listOf(payload, "example.com"), SENTRY_TRACE, BAGGAGE)

      val result = runInjection(script, "example.com")

      assertThat(result.pwned).isFalse()
      assertThat(result.metas).hasSize(2)
    }
  }

  @Test
  fun `preserves random sentry-trace values as inert content`() {
    val chars = "\"'`\\\${}();/<>\n\r\t  abc0= ,"
    val random = java.util.Random(123456789)
    repeat(200) {
      val payload = buildString {
        repeat(1 + random.nextInt(40)) { append(chars[random.nextInt(chars.length)]) }
      }

      val result = runInjection(script(sentryTrace = payload), "example.com")

      assertThat(result.pwned).isFalse()
      assertThat(result.metas).contains(Meta("sentry-trace", payload))
    }
  }

  companion object {
    private const val SENTRY_TRACE = "d4cda95b652f4a1592b449d5929fda1b-6e0c63257de34c92-1"
    private const val NEW_SENTRY_TRACE = "11111111111111111111111111111111-2222222222222222-1"
    private const val BAGGAGE =
      "sentry-trace_id=d4cda95b652f4a1592b449d5929fda1b,sentry-environment=prod"
    private const val NEW_BAGGAGE =
      "sentry-trace_id=11111111111111111111111111111111,sentry-environment=prod"

    private val BREAKOUT_PAYLOADS =
      listOf(
        "\");window.__pwned=1;(\"",
        "');window.__pwned=1;('",
        "`;window.__pwned=1;`",
        "\${window.__pwned=1}",
        "</script><script>window.__pwned=1;</script>",
        "\\\";window.__pwned=1;//",
        "\"}]);window.__pwned=1;//",
        "\nwindow.__pwned=1;\n",
        "\rwindow.__pwned=1;\r",
        " window.__pwned=1;",
        " window.__pwned=1;",
        "abc\u0000;window.__pwned=1;",
      )
  }
}
