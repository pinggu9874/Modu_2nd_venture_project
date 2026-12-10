import {spawnSync} from 'node:child_process'
import {fileURLToPath} from 'node:url'
import path from 'node:path'
const child=spawnSync(process.execPath,[path.join(path.dirname(fileURLToPath(import.meta.url)),'enrollment-poll-v077.cjs'),'fixed',process.argv[2]],{stdio:'inherit',env:process.env})
process.exitCode=child.status??1
