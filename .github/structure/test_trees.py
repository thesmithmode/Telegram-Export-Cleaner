import unittest

from trees import measure


def metrics(path, source):
    return {name: (line, values) for name, line, values in measure(path, source.encode())}


class TreeMetricsTests(unittest.TestCase):
    def test_java_class_methods_and_controls(self):
        found = metrics('Example.java', '''class Example {
  private int run(boolean x) {
    if (x) {
      while (x) { return 1; }
    }
    return 0;
  }
  void empty() {}
}''')
        self.assertEqual(found['Example'], (1, {'class_lines': 9, 'methods': 2}))
        self.assertEqual(found['Example.run(boolean)'], (2, {'function_lines': 6, 'complexity': 3, 'nesting': 2}))
        self.assertEqual(found['Example.empty()'][1]['complexity'], 1)

    def test_callback_and_recovered_syntax(self):
        found = metrics('app.js', 'items.map(x => x ? 1 : 0);')
        self.assertEqual(found['<callback:items.map()>'][1]['complexity'], 2)
        with self.assertWarnsRegex(RuntimeWarning, 'app.js'):
            metrics('app.js', 'function incomplete( {')

    def test_javascript_module_extensions(self):
        for ext in ('js', 'jsx', 'mjs', 'cjs'):
            with self.subTest(ext=ext):
                found = metrics('example.' + ext, 'const f = () => { if (true) return 1; };')
                self.assertEqual(found['f'][1], {'function_lines': 1, 'complexity': 2, 'nesting': 1})
