"""Offline checks for the Locust cookie, XML and HTML selectors (no Locust install needed)."""
import sys
import types
import unittest
from urllib.parse import quote

# The plugin imports only RescheduleTask from locust.
locust = types.ModuleType("locust")
exception = types.ModuleType("locust.exception")


class RescheduleTask(Exception):
    pass


exception.RescheduleTask = RescheduleTask
sys.modules["locust"] = locust
sys.modules["locust.exception"] = exception
sys.path.insert(0, sys.argv.pop(1))
import miniperf_correlation as plugin  # noqa: E402


class Headers(dict):
    def __init__(self, items, cookies=()):
        super().__init__(items)
        self._cookies = list(cookies)

    def getlist(self, name):
        if name == "set-cookie":
            return self._cookies
        return [v for k, v in self.items() if k.lower() == name]


class Response:
    def __init__(self, body=b"", media=None, cookies=None):
        self.url = "https://example.test/books"
        self.content = body.encode() if isinstance(body, str) else body
        self.headers = {"Content-Type": media} if media else {}
        self.raw = types.SimpleNamespace(headers=Headers(self.headers, cookies or []))
        self.failed = False

    def failure(self, _):
        self.failed = True


def run(response, selector):
    variables = {}
    plugin.extract(response, {"order": selector}, variables)
    return variables["order"]


class Selectors(unittest.TestCase):
    def rejects(self, response, selector):
        variables = {}
        with self.assertRaises(RescheduleTask):
            plugin.extract(response, {"order": selector}, variables)
        self.assertEqual(variables, {})
        self.assertTrue(response.failed)

    def test_cookie(self):
        self.assertEqual(run(Response(cookies=["sid=A%2B1; Path=/; HttpOnly", "o=1"]), {"setCookie": "sid"}), "A%2B1")
        for cookies in ([], ["other=1"], ["sid=a", "sid=b; Path=/x"], ["sid="], ["sid=a,b"]):
            self.rejects(Response(cookies=cookies), {"setCookie": "sid"})
        self.rejects(Response(cookies=["sid=a"]), {"setCookie": "bad name"})

    def test_xml(self):
        doc = '<?xml version="1.0"?><!-- c --><o id="A&amp;1"><a><id>x &lt; y</id></a><n/></o>'
        for media in ("application/xml; charset=utf-8", "text/xml"):
            self.assertEqual(run(Response(doc, media), {"xml": "/o/a/id"}), "x < y")
        self.assertEqual(run(Response(doc, "application/xml"), {"xml": "/o/@id"}), "A&1")
        for body, path in [
            (doc, "/o/missing"), (doc, "/o/n"), (doc, "/o/a"), (doc, "/o/@none"), (doc, "//id"),
            (doc, "/o/a/id[1]"), (doc, "/ns:o"), (doc, "/o/a/id/@x"), (doc, "/o/a/*"),
            ("<o><i>1</i><i>2</i></o>", "/o/i"),
            ('<!DOCTYPE o [<!ENTITY e "x">]><o><i>&e;</i></o>', "/o/i"),
            ("<o><i><![CDATA[1]]></i></o>", "/o/i"),
            ('<o xmlns:p="u"><p:i>1</p:i></o>', "/o/i"),
            ("<o><i>1</o></i>", "/o/i"), ("<o><i>1</i>", "/o/i"), ("<o><i>1</i></o><p/>", "/o/i"),
            ('<o a="1" a="2"><i>1</i></o>', "/o/@a"), ("<o><i>&#49;</i></o>", "/o/i"),
            ("<o><i>&bad;</i></o>", "/o/i"), ("<o><i>1<j/></i></o>", "/o/i"),
            ("<o>x<i>1</i></o>", "/o"), ("x<o><i>1</i></o>", "/o/i"),
            ("<o><i>" + "a" * 4097 + "</i></o>", "/o/i"),
        ]:
            self.rejects(Response(body, "application/xml"), {"xml": path})
        self.rejects(Response(doc, "text/plain"), {"xml": "/o/a/id"})
        self.rejects(Response(b"", "application/xml"), {"xml": "/o/a/id"})

    def test_html(self):
        page = ('<form><input type="hidden" name="csrf" value="t&amp;1"><input name=\'other\' value="z"></form>'
                '<!-- <input name="csrf" value="old"> -->')
        self.assertEqual(run(Response(page, "text/html"), {"html": "csrf"}), "t&1")
        for body in (page + '<INPUT NAME="csrf" VALUE="2">', '<input name="csrf">', '<input name="x" value="1">',
                     '<input name="csrf" value="1" value="2">', '<input name="csrf" value="">',
                     '<!-- <input name="csrf" value="1">', '<input name="csrf" value="&bad;">'):
            self.rejects(Response(body, "text/html"), {"html": "csrf"})
        self.rejects(Response(page, "text/plain"), {"html": "csrf"})
        self.rejects(Response(page, "text/html"), {"html": "1bad"})

    def test_unknown_selector_fails_closed(self):
        self.rejects(Response("<input name='a' value='1'>", "text/html"), {"css": "input"})
        self.rejects(Response("<input name='a' value='1'>", "text/html"), {"html": "a", "setCookie": "x"})

    def test_reuse_is_raw_for_params(self):
        variables = {}
        plugin.extract(Response("<o><i>a b+</i></o>", "text/xml"), {"v": {"xml": "/o/i"}}, variables)
        self.assertEqual(plugin.query({"ref": "v"}, variables), {"ref": "a b+"})
        self.assertEqual(quote("a b+"), "a%20b%2B")


class Expiry(unittest.TestCase):
    def test_ttl_and_isolation(self):
        clock = [100.0]
        plugin.time.monotonic = lambda: clock[0]
        response = Response("<o><i>a</i></o>", "text/xml")
        variables = {}
        plugin.extract(response, {"v": {"xml": "/o/i"}}, variables, {"v": 500})
        clock[0] = 100.5
        self.assertEqual(plugin.query({"ref": "v"}, variables), {"ref": "a"})
        clock[0] = 100.501
        with self.assertRaises(RuntimeError):
            plugin.query({"ref": "v"}, variables)
        # Without a ttl the value lives for the iteration.
        plain = {}
        plugin.extract(response, {"v": {"xml": "/o/i"}}, plain)
        clock[0] = 99999
        self.assertEqual(plugin.query({"ref": "v"}, plain), {"ref": "a"})
        # A refresh replaces the deadline.
        plugin.extract(Response("<o><i>b</i></o>", "text/xml"), {"w": {"xml": "/o/i"}}, variables, {"w": 100})
        self.assertEqual(plugin.query({"ref": "w"}, variables), {"ref": "b"})
        for ttl in ({"v": 0}, {"v": -1}, {"v": 1.5}, {"v": "5"}, {"v": 3600001}, {"other": 5}, [], True):
            fresh = {}
            with self.assertRaises(RescheduleTask):
                plugin.extract(Response("<o><i>a</i></o>", "text/xml"), {"v": {"xml": "/o/i"}}, fresh, ttl)
            self.assertEqual(fresh, {})
        # Four users, four dicts: no cross-user value.
        users = [{} for _ in range(4)]
        for n, user in enumerate(users):
            plugin.extract(Response("<o><i>u%d</i></o>" % n, "text/xml"), {"v": {"xml": "/o/i"}}, user, {"v": 100})
        for n, user in enumerate(users):
            self.assertEqual(plugin.query({"ref": "v"}, user), {"ref": "u%d" % n})


class Hostile(unittest.TestCase):
    def test_linear_time(self):
        import time
        bodies = ['<input "' * 4096, '<input ' * 4096, '<input ' + 'a' * 32000, '<!--' * 8192,
                  '<input a=b ' * 2900, '<input name="x" ' + 'a ' * 15000, '<input ' + 'a-' * 15000]
        for body in bodies:
            started = time.perf_counter()
            Selectors().rejects(Response(body[:32768], "text/html"), {"html": "x"})
            self.assertLess((time.perf_counter() - started) * 1000, 100, body[:20])

    def test_when_respects_ttl(self):
        clock = [10.0]
        plugin.time.monotonic = lambda: clock[0]
        variables = {}
        plugin.extract(Response("<o><i>a</i></o>", "text/xml"), {"v": {"xml": "/o/i"}}, variables, {"v": 1000})
        self.assertTrue(plugin.is_value(variables, "v", "a"))
        self.assertFalse(plugin.is_value(variables, "v", "b"))
        self.assertFalse(plugin.is_value(variables, "missing", "a"))
        clock[0] = 11.001
        self.assertFalse(plugin.is_value(variables, "v", "a"))


if __name__ == "__main__":
    unittest.main()
