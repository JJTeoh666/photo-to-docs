import test from 'node:test';
import assert from 'node:assert/strict';
class Element {
  constructor(tag) { this.tag = tag; this.children = []; this.textContent = ''; this.style = {}; }
  append(...children) { this.children.push(...children); }
  replaceChildren(...children) { this.children = children; }
  addEventListener() {}
}
const root = new Element('main');
globalThis.window = {};
globalThis.document = { compatMode: 'CSS1Compat', getElementById: () => root, createElement: tag => new Element(tag) };
await import('../src/preview.js');
test('diagram image and caption render between surrounding text', () => {
  window.renderNote([
    { type: 'paragraph', tokens: [{ text: 'Before' }] },
    { type: 'image', caption: 'Graph <script>', width: 600, height: 450, url: 'https://appassets.androidplatform.net/diagrams/note-1/image-1.jpg' },
    { type: 'paragraph', tokens: [{ text: 'After' }] },
  ]);
  assert.deepEqual(root.children.map(e => e.tag), ['p', 'figure', 'p']);
  assert.equal(root.children[1].children[0].tag, 'img');
  assert.equal(root.children[1].children[0].style.aspectRatio, '600 / 450');
  assert.equal(root.children[1].children[1].textContent, 'Graph <script>');
});
test('unregistered and remote URLs become visible placeholders', () => {
  for (const url of ['', 'https://example.com/photo.jpg', 'file:///private/photo.jpg', 'https://appassets.androidplatform.net/diagrams/../secret.jpg']) {
    window.renderNote([{ type: 'image', caption: 'Graph', url }]);
    assert.equal(root.children[0].children[0].tag, 'p');
    assert.equal(root.children[0].children[0].textContent, 'Missing diagram: Graph');
  }
});
