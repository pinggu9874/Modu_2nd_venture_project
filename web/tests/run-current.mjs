import {spawnSync} from 'node:child_process'

import {mkdirSync,writeFileSync} from 'node:fs'

import {fileURLToPath} from 'node:url'

import path from 'node:path'

import assert from 'node:assert/strict'

const folder=path.dirname(fileURLToPath(import.meta.url))

const out=path.resolve(process.argv[2]||'browser-results-'+Date.now())

mkdirSync(out,{recursive:false})

const cases=['enrollment-poll-v077','global-sos-v077','sos-feed-v076','operations-components','operations-preservation','workflow-components','workflow-preservation',

  'account-boundary-v045','credential-preservation-v045','preservation-v046','risk-preservation']

const results=[]

for(const name of cases){

  const report=path.join(out,name+'.json')

  const r=spawnSync(process.execPath,[path.join(folder,name+'.mjs'),report],{stdio:'inherit',env:process.env})

  results.push({suite:name,exit_code:r.status})

}

writeFileSync(path.join(out,'suite.json'),JSON.stringify(results,null,2),{flag:'wx'})

assert(results.every(r=>r.exit_code===0),'One or more browser regressions failed')

