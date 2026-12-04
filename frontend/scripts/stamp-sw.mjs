import { createHash } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'

const worker = await readFile('dist/sw.js', 'utf8')
const assets = await Promise.all([
  'index.html', 'manifest.webmanifest', 'icon-192.png', 'icon-512.png',
  'watercolor-bud.webp', 'watercolor-rose.webp', 'watercolor-paper.webp',
]
  .map(file => readFile('dist/' + file)))
const hash = createHash('sha256').update(worker)
for (const asset of assets) hash.update(asset)
await writeFile('dist/sw.js', worker.replace('rose-shell-build', 'rose-shell-' + hash.digest('hex').slice(0, 12)))
