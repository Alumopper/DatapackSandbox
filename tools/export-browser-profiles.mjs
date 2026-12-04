import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { resolve } from 'node:path'

const [input, output] = process.argv.slice(2)
const { default: defaultVersion, profiles } = JSON.parse(await readFile(input, 'utf8'))
const files = {}

await mkdir(output, { recursive: true })
for (const { id, javaMajor, dataVersion, dataPackFormat, commandRoots } of profiles) {
  const name = `${id}.json`
  files[id] = name
  await writeFile(resolve(output, name), `${JSON.stringify({ id, javaMajor, dataVersion, dataPackFormat, commandRoots })}\n`)
}
await writeFile(resolve(output, 'index.json'), `${JSON.stringify({ default: defaultVersion, profiles: files }, null, 2)}\n`)
