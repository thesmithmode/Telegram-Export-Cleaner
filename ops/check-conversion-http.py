"""Real Tomcat, multipart parsing, Redis reservations and wire-level TXT framing."""
import gzip
import http.client
import json
import os
import unittest
from uuid import uuid4


class ConversionHttpTests(unittest.TestCase):
    def request(self, data, content_type, key):
        client = http.client.HTTPConnection("127.0.0.1", 8080, timeout=15)
        try:
            client.request("POST", "/api/convert", data, {
                "X-API-Key": os.environ["JAVA_API_KEY"],
                "Idempotency-Key": key,
                "Content-Type": content_type,
                "Accept-Encoding": "gzip",
            })
            response = client.getresponse()
            return response.status, response.headers, response.read()
        finally:
            client.close()

    def convert(self, key, worker=False):
        export = {"messages": [{"date": "2026-03-01T10:00:00", "text": "Пример" * 500}]}
        parts = ['--fixture', 'Content-Disposition: form-data; name="file"; filename="export.json"',
                 'Content-Type: application/json', '', json.dumps(export)]
        if worker:
            parts.extend(['--fixture', 'Content-Disposition: form-data; name="taskId"', '', 'smoke-task'])
        parts.extend(['--fixture--', ''])
        return self.request("\r\n".join(parts).encode(), "multipart/form-data; boundary=fixture", key)

    def test_bad_boundary_returns_json_and_releases_idempotency_key(self):
        key = str(uuid4())
        code, headers, body = self.request(b"invalid", "multipart/form-data", key)
        with self.subTest("malformed"):
            self.assertEqual(code, 400)
            self.assertEqual(headers.get_content_type(), "application/json")
            if headers.get("Content-Encoding") == "gzip":
                body = gzip.decompress(body)
            self.assertIn("message", json.loads(body))
        self.assertEqual(self.convert(key)[0], 200)

    def test_wire_length_and_worker_only_marker(self):
        for worker in (False, True):
            with self.subTest(worker=worker):
                code, headers, body = self.convert(str(uuid4()), worker)
                self.assertEqual(code, 200)
                self.assertEqual(headers.get("Content-Length"), str(len(body)))
                self.assertIn(("Пример" * 500).encode(), body)
                self.assertEqual(body.endswith(b"\n##OK##"), worker)


if __name__ == "__main__":
    unittest.main()
