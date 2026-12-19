#!/usr/bin/env node
'use strict'

// End-to-end lighting & existing-world upgrade verification for WorldHeightLimit on Paper 26.3+.
// Tests:
//   1. Vanilla baseline pregen in Overworld, Nether, and End (existing chunks + structures/torches/markers).
//   2. Optional old-version (2.0.0) bug reproduction (verifies missing ambient_light_color in memory).
//   3. Upgrade boot #1 with target plugin JAR (verifies startup diagnostics + honest /whl debug + removed /whl fill/platform).
//   4. Active boot #2 (verifies DimensionType attributes, existing + new chunk lighting in all 3 dims, and real client lighting).
//   5. Corrupted pitch-black chunk injection (.mca SkyLight/BlockLight zeroed) + safe recovery via /whl relight with zero block loss,
//      plus invalid-YAML /whl reload protection.
const fs = require('node:fs')
const fsp = require('node:fs/promises')
const path = require('node:path')
const os = require('node:os')
const net = require('node:net')
const zlib = require('node:zlib')
const { spawn } = require('node:child_process')
const mineflayer = require('mineflayer')
const { Vec3 } = require('vec3')

const repo = path.resolve(__dirname, '../..')
const mcVersion = process.env.MC_VERSION || '26.3'
const botVersion = process.env.BOT_VERSION || '26.1'
const java = process.env.JAVA_BIN || 'java'
const pluginJar = path.resolve(process.env.PLUGIN_JAR || path.join(repo, 'build/libs/WorldHeightLimit-v2.0.2-Server-1.17-26.3.jar'))
const oldPluginJar = process.env.OLD_PLUGIN_JAR ? path.resolve(process.env.OLD_PLUGIN_JAR) : null
const observerJar = path.resolve(process.env.OBSERVER_JAR || path.join(repo, 'work/height-smoke/HeightSmokeObserver.jar'))
const smokeRoot = path.resolve(process.env.SMOKE_ROOT || path.join(repo, 'work/height-smoke'))
const versionRoot = path.join(smokeRoot, mcVersion)
const lab = path.join(versionRoot, 'lighting-' + new Date().toISOString().replace(/[:.]/g, '-'))
const serverJar = path.join(lab, 'paper.jar')
const cachedServerJar = path.join(versionRoot, 'paper.jar')
const reportPath = path.join(lab, 'lighting-report.json')
const report = { minecraft: mcVersion, botVersion, pluginJar, oldPluginJar, checks: {}, status: 'BLOCKED' }

function delay(ms) { return new Promise(r => setTimeout(r, ms)) }
function assert(cond, msg) { if (!cond) throw new Error('ASSERTION FAILED: ' + msg) }
function stripAnsi(s) { return s.replace(/\x1b\[[0-9;]*m/g, '') }

async function freePort() {
  const s = net.createServer()
  await new Promise((res, rej) => s.once('error', rej).listen(0, '127.0.0.1', res))
  const port = s.address().port
  await new Promise(res => s.close(res))
  return port
}

async function waitFor(pred, msg, ms = 180000) {
  const start = Date.now()
  while (Date.now() - start < ms) {
    const v = pred()
    if (v) return v
    await delay(200)
  }
  throw new Error('Timed out: ' + msg)
}

async function copyCachedAssets() {
  assert(fs.existsSync(cachedServerJar), `Cached Paper JAR missing: ${cachedServerJar}`)
  await fsp.copyFile(cachedServerJar, serverJar)
  // Reuse any cached Mojang/Paper unpacked jars from previous runs to avoid redownloading.
  const entries = await fsp.readdir(versionRoot, { withFileTypes: true })
  for (const e of entries) {
    if (!e.isDirectory() || e.name.startsWith('lighting-')) continue
    const mojang = path.join(versionRoot, e.name, 'cache', `mojang_${mcVersion}.jar`)
    const verJar = path.join(versionRoot, e.name, 'versions', mcVersion, `paper-${mcVersion}.jar`)
    if (fs.existsSync(mojang)) {
      await fsp.mkdir(path.join(lab, 'cache'), { recursive: true })
      await fsp.copyFile(mojang, path.join(lab, 'cache', `mojang_${mcVersion}.jar`))
    }
    if (fs.existsSync(verJar)) {
      await fsp.mkdir(path.join(lab, 'versions', mcVersion), { recursive: true })
      await fsp.copyFile(verJar, path.join(lab, 'versions', mcVersion, `paper-${mcVersion}.jar`))
    }
    if (fs.existsSync(mojang) || fs.existsSync(verJar)) break
  }
  // Copy cached ViaVersion/ViaBackwards when BOT_VERSION differs from MC_VERSION.
  const bridgeDir = path.join(smokeRoot, 'bridge')
  if (fs.existsSync(bridgeDir)) {
    let copied = 0
    for (const f of await fsp.readdir(bridgeDir)) {
      if (f.endsWith('.jar')) {
        await fsp.copyFile(path.join(bridgeDir, f), path.join(lab, 'plugins', f))
        copied++
      }
    }
    if (botVersion !== mcVersion) {
      assert(copied > 0, `BOT_VERSION (${botVersion}) != MC_VERSION (${mcVersion}) requires ViaVersion/ViaBackwards JARs in ${bridgeDir}`)
    }
  } else if (botVersion !== mcVersion) {
    throw new Error(`BOT_VERSION (${botVersion}) != MC_VERSION (${mcVersion}) requires ViaVersion/ViaBackwards bridge dir: ${bridgeDir}`)
  }
}

async function startServer(phase) {
  const logPath = path.join(lab, `${phase}.console.log`)
  const out = fs.createWriteStream(logPath, { flags: 'w' })
  const child = spawn(java, ['-Xms512M', '-Xmx2G', '-jar', serverJar, '--nogui'], { cwd: lab, stdio: ['pipe', 'pipe', 'pipe'] })
  let buf = ''
  let exited = false
  child.on('exit', () => { exited = true })
  for (const st of [child.stdout, child.stderr]) {
    st.on('data', d => { const s = d.toString(); buf += s; out.write(s) })
  }
  const send = cmd => child.stdin.write(cmd + '\n')
  try {
    await waitFor(() => {
      if (exited) throw new Error(`Server exited early in ${phase}; see ${logPath}`)
      return /Done \([\d.]+s\)!/.test(buf)
    }, `server ready in ${phase}`)
  } catch (err) {
    if (!exited) {
      try { child.kill() } catch (_) {}
    }
    out.end()
    throw err
  }
  return {
    send, logPath,
    get log() { return stripAnsi(buf) },
    linesMatching(re) { return stripAnsi(buf).split(/\r?\n/).filter(l => re.test(l)) },
    async cmdAndWait(cmd, marker, ms = 20000) {
      const fromIndex = stripAnsi(buf).length
      send(cmd)
      await waitFor(() => {
        const clean = stripAnsi(buf)
        const idx = clean.indexOf(marker, fromIndex)
        return idx !== -1 && clean.indexOf('\n', idx) !== -1
      }, `marker "${marker}" after "${cmd}"`, ms)
      return stripAnsi(buf).slice(fromIndex)
    },
    async stop() {
      try {
        if (!exited) send('stop')
        await waitFor(() => exited, `server stop in ${phase}`, 45000)
      } finally {
        if (!exited) {
          try { child.kill() } catch (_) {}
        }
        out.end()
      }
    }
  }
}

function parseBlockProbe(text, tag, world) {
  const re = new RegExp(`HPROBE_BLK tag=${tag} world=${world} xyz=(-?\\d+),(-?\\d+),(-?\\d+) type=(\\S+) sky=(\\d+) blk=(\\d+) lvl=(\\d+)`)
  const m = text.match(re)
  assert(m, `Missing block probe tag=${tag} world=${world}`)
  return { x: +m[1], y: +m[2], z: +m[3], type: m[4], sky: +m[5], blk: +m[6], lvl: +m[7] }
}

function parseDimProbe(text, tag, world) {
  const re = new RegExp(`HPROBE_DIM tag=${tag} world=${world} .*?minY=(-?\\d+) maxY=(-?\\d+) hasSky=(\\S+) ambient=(\\S+) logicalH=(\\d+) hasAmbientColor=(\\S+) clock=(.*?) attrs=(.*)$`, 'm')
  const m = text.match(re)
  assert(m, `Missing dim probe tag=${tag} world=${world}`)
  return {
    minY: +m[1], maxY: +m[2], hasSky: m[3] === 'true', ambient: parseFloat(m[4]),
    logicalH: +m[5], hasAmbientColor: m[6] === 'true', clock: m[7], attrs: m[8]
  }
}

function parseChunkSky(text, tag, world, y) {
  const re = new RegExp(`HPROBE_CHUNK tag=${tag} world=${world} .*? y${y}=(\\d+)/(\\d+)/(\\d+)\\((\\S+)\\)`)
  const m = text.match(re)
  assert(m, `Missing chunk probe y${y} tag=${tag} world=${world}`)
  return { sky: +m[1], blk: +m[2], lvl: +m[3], type: m[4] }
}

// Corrupt all SkyLight and BlockLight nibble arrays to 0x00 in chunk (cx, cz) of an .mca file,
// preserving all blocks and StarLight flags so Paper trusts the corrupted light on load.
function corruptChunkLightInMca(mcaPath, cx, cz) {
  const file = Buffer.from(fs.readFileSync(mcaPath))
  const idx = ((cx & 31) + (cz & 31) * 32) * 4
  const sectorOffset = ((file[idx] << 16) | (file[idx + 1] << 8) | file[idx + 2]) * 4096
  const sectorCount = file[idx + 3]
  assert(sectorOffset > 0 && sectorCount > 0, `Chunk (${cx},${cz}) missing in ${mcaPath}`)
  const compressedLen = file.readUInt32BE(sectorOffset)
  const compType = file[sectorOffset + 4]
  assert(compType === 2, `Expected zlib compression (2), got ${compType}`)
  const nbt = Buffer.from(zlib.inflateSync(file.subarray(sectorOffset + 5, sectorOffset + 4 + compressedLen)))

  // Scan NBT byte-array tags named "SkyLight" (8 bytes) or "BlockLight" (10 bytes):
  // TAG_Byte_Array = 0x07, followed by 2-byte name length, name bytes, 4-byte int length (2048), 2048 bytes payload.
  let zeroedSky = 0
  let zeroedBlk = 0
  const targets = [
    { sig: Buffer.concat([Buffer.from([7, 0, 8]), Buffer.from('SkyLight')]), isSky: true },
    { sig: Buffer.concat([Buffer.from([7, 0, 10]), Buffer.from('BlockLight')]), isSky: false }
  ]
  for (const t of targets) {
    let pos = 0
    while ((pos = nbt.indexOf(t.sig, pos)) !== -1) {
      const lenPos = pos + t.sig.length
      if (lenPos + 4 <= nbt.length) {
        const arrLen = nbt.readInt32BE(lenPos)
        if (arrLen === 2048 && lenPos + 4 + 2048 <= nbt.length) {
          nbt.fill(0, lenPos + 4, lenPos + 4 + 2048)
          if (t.isSky) zeroedSky++; else zeroedBlk++
          pos = lenPos + 4 + 2048
          continue
        }
      }
      pos += t.sig.length
    }
  }
  assert(zeroedSky + zeroedBlk > 0, `No light nibble arrays found to corrupt in ${mcaPath} (${cx},${cz})`)
  const recompressed = zlib.deflateSync(nbt)
  const newLen = recompressed.length + 1
  const neededSectors = Math.ceil((newLen + 4) / 4096)
  if (neededSectors <= sectorCount) {
    file.writeUInt32BE(newLen, sectorOffset)
    file[sectorOffset + 4] = 2
    recompressed.copy(file, sectorOffset + 5)
    file.fill(0, sectorOffset + 5 + recompressed.length, sectorOffset + sectorCount * 4096)
    fs.writeFileSync(mcaPath, file)
  } else {
    // Append new sectors at a 4096-byte boundary if recompressed chunk is slightly larger.
    const rem = file.length % 4096
    const paddedFile = rem === 0 ? file : Buffer.concat([file, Buffer.alloc(4096 - rem)])
    const padSectors = Buffer.alloc(neededSectors * 4096)
    padSectors.writeUInt32BE(newLen, 0)
    padSectors[4] = 2
    recompressed.copy(padSectors, 5)
    const newSectorIndex = paddedFile.length / 4096
    const out = Buffer.concat([paddedFile, padSectors])
    out[idx] = (newSectorIndex >> 16) & 0xff
    out[idx + 1] = (newSectorIndex >> 8) & 0xff
    out[idx + 2] = newSectorIndex & 0xff
    out[idx + 3] = neededSectors
    fs.writeFileSync(mcaPath, out)
  }
  return { zeroedSky, zeroedBlk }
}

function maskHasBit(mask, bitIndex) {
  if (!Array.isArray(mask)) return false
  const wordIdx = bitIndex >> 6
  if (wordIdx < 0 || wordIdx >= mask.length) return false
  const bit = bitIndex & 63
  const word = mask[wordIdx]
  if (typeof word === 'bigint') {
    return ((BigInt.asUintN(64, word) >> BigInt(bit)) & 1n) === 1n
  }
  if (Array.isArray(word) && word.length === 2) {
    // node-minecraft-protocol legacy [high32, low32]
    const v = bit < 32 ? word[1] : word[0]
    return (((v >>> (bit & 31)) & 1) === 1)
  }
  return false
}

function maskBitCount(mask) {
  return Array.isArray(mask) ? mask.length * 64 : 0
}

function applyLightMask(targetMap, mask, emptyMask, arrays) {
  const maxBits = Math.max(maskBitCount(mask), maskBitCount(emptyMask))
  let arrIdx = 0
  for (let sec = 0; sec < maxBits; sec++) {
    if (maskHasBit(mask, sec)) {
      const arr = arrays?.[arrIdx++]
      if (arr && arr.length === 2048) {
        targetMap.set(sec, Uint8Array.from(arr))
      }
    } else if (maskHasBit(emptyMask, sec)) {
      targetMap.set(sec, null) // explicitly zeroed section
    }
  }
}

function readStoredWireLight(chunkState, minY, isSky, lx, y, lz) {
  if (!chunkState) return null
  const minLightSec = (minY >> 4) - 1
  const secIndex = (y >> 4) - minLightSec
  const sections = isSky ? chunkState.sky : chunkState.block
  if (!sections.has(secIndex)) return null
  const arr = sections.get(secIndex)
  if (arr === null) return 0
  const idx = ((y & 15) << 8) | ((lz & 15) << 4) | (lx & 15)
  const b = arr[idx >> 1]
  return (idx & 1) === 0 ? (b & 0x0f) : ((b >> 4) & 0x0f)
}

async function connectBot(username, port) {
  const bot = mineflayer.createBot({ host: '127.0.0.1', port, username, version: botVersion, auth: 'offline', hideErrors: true })
  bot.physicsEnabled = false
  bot._wireLight = new Map()
  bot._wireErrors = []
  bot._lightUpdates = 0

  const getOrCreateChunk = key => {
    let st = bot._wireLight.get(key)
    if (!st) {
      st = { sky: new Map(), block: new Map(), updates: 0 }
      bot._wireLight.set(key, st)
    }
    return st
  }

  bot._client.on('map_chunk', packet => {
    const st = { sky: new Map(), block: new Map(), updates: 0 }
    applyLightMask(st.sky, packet.skyLightMask, packet.emptySkyLightMask, packet.skyLight)
    applyLightMask(st.block, packet.blockLightMask, packet.emptyBlockLightMask, packet.blockLight)
    bot._wireLight.set(`${packet.x},${packet.z}`, st)
  })
  bot._client.on('update_light', packet => {
    const st = getOrCreateChunk(`${packet.chunkX},${packet.chunkZ}`)
    applyLightMask(st.sky, packet.skyLightMask, packet.emptySkyLightMask, packet.skyLight)
    applyLightMask(st.block, packet.blockLightMask, packet.emptyBlockLightMask, packet.blockLight)
    st.updates++
    bot._lightUpdates++
  })
  if (botVersion !== mcVersion) {
    const write = bot._client.write.bind(bot._client)
    const movement = new Set(['position', 'position_look', 'look', 'flying'])
    bot._client.write = (name, ...args) => {
      const r = write(name, ...args)
      if (movement.has(name)) write('tick_end', {})
      return r
    }
  }
  await new Promise((res, rej) => {
    const t = setTimeout(() => rej(new Error(`${username} spawn timeout`)), 30000)
    const onSpawn = () => { clearTimeout(t); bot.removeListener('error', onErr); bot.removeListener('kicked', onKick); res() }
    const onErr = e => { clearTimeout(t); bot.removeListener('spawn', onSpawn); bot.removeListener('kicked', onKick); rej(e) }
    const onKick = r => { clearTimeout(t); bot.removeListener('spawn', onSpawn); bot.removeListener('error', onErr); rej(new Error(`${username} kicked: ${JSON.stringify(r)}`)) }
    bot.once('spawn', onSpawn)
    bot.once('error', onErr)
    bot.once('kicked', onKick)
  })
  bot.on('error', e => bot._wireErrors.push(String(e)))
  return bot
}

async function main() {
  assert(fs.existsSync(pluginJar), `Plugin JAR missing: ${pluginJar}`)
  assert(fs.existsSync(observerJar), `Observer JAR missing: ${observerJar}`)
  await fsp.mkdir(path.join(lab, 'plugins'), { recursive: true })
  await copyCachedAssets()
  await fsp.copyFile(observerJar, path.join(lab, 'plugins/HeightSmokeObserver.jar'))

  const port = await freePort()
  await fsp.writeFile(path.join(lab, 'eula.txt'), 'eula=true\n')
  await fsp.writeFile(path.join(lab, 'server.properties'), [
    'server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'white-list=false',
    'spawn-protection=0', 'enable-rcon=false', 'view-distance=4', 'simulation-distance=4',
    'level-seed=123456789', 'motd=WorldHeightLimit lighting smoke', ''
  ].join('\n'))

  // Phase 1: Vanilla pregen of existing chunks across all 3 dimensions.
  const p1 = await startServer('p1-vanilla')
  const baseline = {}
  try {
    p1.send('time set noon')
    p1.send('weather clear')
    for (const [w, dimId, boxY] of [
      ['world', 'minecraft:overworld', 200],
      ['world_nether', 'minecraft:the_nether', 100],
      ['world_the_end', 'minecraft:the_end', 100]
    ]) {
      p1.send(`execute in ${dimId} run forceload add 0 0`)
      await delay(800)
      // Build sealed 3x3x3 dark box at (8, boxY, 8), torch at (12, boxY, 8), diamond marker at (12, boxY - 1, 8)
      await p1.cmdAndWait(`heightprobe fill ${w} 7 ${boxY - 1} 7 9 ${boxY + 1} 9 STONE BOX_WALL`, `HPROBE_FILL tag=BOX_WALL world=${w}`)
      await p1.cmdAndWait(`heightprobe fill ${w} 8 ${boxY} 8 8 ${boxY} 8 AIR BOX_CORE`, `HPROBE_FILL tag=BOX_CORE world=${w}`)
      await p1.cmdAndWait(`heightprobe platform ${w} 12 ${boxY - 1} 8 1 DIAMOND_BLOCK MARKER`, `HPROBE_FILL tag=MARKER world=${w}`)
      await p1.cmdAndWait(`heightprobe fill ${w} 12 ${boxY} 8 12 ${boxY} 8 TORCH TORCH`, `HPROBE_FILL tag=TORCH world=${w}`)
      await delay(1200)
      const dimOut = await p1.cmdAndWait(`heightprobe dim ${w} P1`, `HPROBE_DIM tag=P1 world=${w}`)
      const dim = parseDimProbe(dimOut, 'P1', w)
      assert(dim.hasAmbientColor === true, `Vanilla ${w} must have ambient_light_color`)
      const darkOut = await p1.cmdAndWait(`heightprobe block ${w} 8 ${boxY} 8 P1_DARK`, `HPROBE_BLK tag=P1_DARK world=${w}`)
      const dark = parseBlockProbe(darkOut, 'P1_DARK', w)
      assert(dark.sky === 0 && dark.blk === 0, `Vanilla ${w} darkbox expected 0/0, got ${dark.sky}/${dark.blk}`)
      const torchOut = await p1.cmdAndWait(`heightprobe block ${w} 12 ${boxY} 8 P1_TORCH`, `HPROBE_BLK tag=P1_TORCH world=${w}`)
      const torch = parseBlockProbe(torchOut, 'P1_TORCH', w)
      assert(torch.blk === 14, `Vanilla ${w} torch expected blk=14, got ${torch.blk}`)
      baseline[w] = { dim: { minY: dim.minY, maxY: dim.maxY, hasAmbientColor: dim.hasAmbientColor }, dark, torch }
    }
    p1.send('save-all')
    await delay(2000)
  } finally { await p1.stop() }
  report.checks.phase1VanillaBaseline = baseline

  // Phase 2 (optional): Reproduce v2.0.0 bug before upgrading.
  if (oldPluginJar) {
    assert(fs.existsSync(oldPluginJar), `OLD_PLUGIN_JAR missing: ${oldPluginJar}`)
    await fsp.copyFile(oldPluginJar, path.join(lab, 'plugins/WorldHeightLimit.jar'))
    const p2a = await startServer('p2a-v200-boot1')
    await p2a.stop()
    const p2b = await startServer('p2b-v200-active')
    const v200Repro = {}
    try {
      for (const w of ['world', 'world_nether', 'world_the_end']) {
        const out = await p2b.cmdAndWait(`heightprobe dim ${w} P2_V200`, `HPROBE_DIM tag=P2_V200 world=${w}`)
        const dim = parseDimProbe(out, 'P2_V200', w)
        assert(dim.hasAmbientColor === false, `Expected v2.0.0 bug: missing ambient_light_color in ${w}`)
        v200Repro[w] = { hasAmbientColor: dim.hasAmbientColor, clock: dim.clock, destroyOnUseFalse: dim.attrs.includes('destroyOnUse=false') }
      }
      assert(v200Repro.world_the_end.clock === 'Optional.empty', 'Expected v2.0.0 End missing default_clock')
    } finally { await p2b.stop() }
    report.checks.phase2V200BugReproduced = v200Repro
  }

  // Phase 3: Install/Upgrade to 2.0.2 (Boot #1) -> check honest warnings, /whl debug, relight guard, removed /whl fill & /whl platform.
  await fsp.copyFile(pluginJar, path.join(lab, 'plugins/WorldHeightLimit.jar'))
  const p3 = await startServer('p3-v202-boot1')
  try {
    assert(!p3.log.includes('Installed filter for heightmap warning spam'), 'Log4j2 heightmap filter must be removed in 2.0.2')
    assert(p3.log.includes('Updated datapack in'), '2.0.2 Boot #1 must regenerate datapack')
    assert(p3.log.includes('Existing region files were detected'), '2.0.2 Boot #1 must detect existing region files')
    if (oldPluginJar) {
      assert(p3.log.includes('missing minecraft:visual/ambient_light_color'), '2.0.2 Boot #1 must warn about loaded 2.0.0 missing ambient_light_color')
    }
    const debugOut = await p3.cmdAndWait('whl debug', 'Status:', 10000)
    assert(debugOut.includes('Restart required'), `Expected honest Restart required in /whl debug on Boot #1, got:\n${debugOut}`)
    if (oldPluginJar) {
      assert(debugOut.includes('MISSING (restart required)'), `Expected MISSING ambient_light_color in /whl debug on Boot #1, got:\n${debugOut}`)
      const endDebug = await p3.cmdAndWait('whl debug world_the_end', 'Status:', 10000)
      assert(endDebug.includes('MISSING (restart required)'), `Expected MISSING ambient_light_color in /whl debug world_the_end on Boot #1, got:\n${endDebug}`)
      const refusedRelight = await p3.cmdAndWait('whl relight all', 'Refusing to relight', 10000)
      assert(refusedRelight.includes('Perform ONE MORE full server restart first'), `Expected restart-first guidance when refusing relight, got:\n${refusedRelight}`)
    }
    const fillOut = await p3.cmdAndWait('whl fill 0 100 0 1 100 1 stone', 'Usage: /whl <reload|status|debug|worlds|set|relight|help>', 10000)
    assert(!fillOut.includes('Filled'), '/whl fill must be removed')
    const platOut = await p3.cmdAndWait('whl platform 2 stone', 'Usage: /whl <reload|status|debug|worlds|set|relight|help>', 10000)
    assert(!platOut.includes('Platform created'), '/whl platform must be removed')
    report.checks.phase3Boot1UpgradeDiagnostics = 'PASS'
  } finally { await p3.stop() }

  // Phase 4: Boot #2 with 2.0.2 ACTIVE -> verify DimensionType, existing + new chunks across all 3 dims, and real client lighting.
  const p4 = await startServer('p4-v202-active')
  const p4Results = { dimensions: {}, existingChunks: {}, newChunks: {} }
  try {
    const errors = p4.linesMatching(/\bERROR\b|Exception:|ArrayIndexOutOfBounds/i)
    assert(errors.length === 0, `Unexpected server errors in Boot #2:\n${errors.join('\n')}`)

    const debugOut = await p4.cmdAndWait('whl debug', 'Status:', 10000)
    assert(debugOut.includes('Loaded ambient light: present'), `/whl debug must show ambient light present:\n${debugOut}`)
    assert(debugOut.includes('Status: OK'), `/whl debug must report OK on Boot #2:\n${debugOut}`)
    p4Results.debugOk = true

    p4.send('time set noon')
    p4.send('weather clear')
    for (const [w, boxY, expectSky, expectEndClock] of [
      ['world', 200, true, false],
      ['world_nether', 100, false, false],
      ['world_the_end', 100, true, true]
    ]) {
      const dimOut = await p4.cmdAndWait(`heightprobe dim ${w} P4`, `HPROBE_DIM tag=P4 world=${w}`)
      const dim = parseDimProbe(dimOut, 'P4', w)
      assert(dim.maxY === 2031, `${w} expected maxY=2031, got ${dim.maxY}`)
      assert(dim.hasAmbientColor === true, `${w} must have ambient_light_color`)
      if (expectEndClock) {
        assert(dim.clock.includes('minecraft:the_end'), `End must have default_clock minecraft:the_end, got ${dim.clock}`)
        assert(dim.attrs.includes('destroyOnUse=true'), `End bed_rule must have destroyOnUse=true`)
        assert(dim.attrs.includes('minecraft:gameplay/straw_bed_rule='), `End must have straw_bed_rule`)
      } else if (w === 'world_nether') {
        assert(dim.attrs.includes('destroyOnUse=true'), `Nether bed_rule must have destroyOnUse=true`)
        assert(dim.attrs.includes('minecraft:gameplay/straw_bed_rule='), `Nether must have straw_bed_rule`)
      } else {
        assert(dim.attrs.includes('minecraft:gameplay/straw_bed_rule='), `Overworld must have straw_bed_rule`)
      }
      p4Results.dimensions[w] = { minY: dim.minY, maxY: dim.maxY, hasAmbientColor: dim.hasAmbientColor, clock: dim.clock }

      // Existing chunk (0,0): verify data integrity + lighting from surface to Y=2000
      const exOut = await p4.cmdAndWait(`heightprobe chunk ${w} 0 0 P4_EX0`, `HPROBE_CHUNK tag=P4_EX0 world=${w}`)
      const markerOut = await p4.cmdAndWait(`heightprobe block ${w} 12 ${boxY - 1} 8 P4_MARKER`, `HPROBE_BLK tag=P4_MARKER world=${w}`)
      const marker = parseBlockProbe(markerOut, 'P4_MARKER', w)
      assert(marker.type === 'DIAMOND_BLOCK', `${w} marker block lost! Got ${marker.type}`)
      const darkOut = await p4.cmdAndWait(`heightprobe block ${w} 8 ${boxY} 8 P4_DARK`, `HPROBE_BLK tag=P4_DARK world=${w}`)
      const dark = parseBlockProbe(darkOut, 'P4_DARK', w)
      assert(dark.sky === 0 && dark.blk === 0, `${w} existing darkbox expected 0/0, got ${dark.sky}/${dark.blk}`)
      const torchOut = await p4.cmdAndWait(`heightprobe block ${w} 12 ${boxY} 8 P4_TORCH`, `HPROBE_BLK tag=P4_TORCH world=${w}`)
      const torch = parseBlockProbe(torchOut, 'P4_TORCH', w)
      assert(torch.type === 'TORCH' && torch.blk === 14, `${w} existing torch expected TORCH blk=14, got ${torch.type} blk=${torch.blk}`)
      const y320 = parseChunkSky(exOut, 'P4_EX0', w, 320)
      const y2000 = parseChunkSky(exOut, 'P4_EX0', w, 2000)
      if (expectSky) {
        assert(y320.sky === 15 && y2000.sky === 15, `${w} existing open sky expected 15 at Y=320/2000, got ${y320.sky}/${y2000.sky}`)
      } else {
        assert(y320.sky === 0 && y2000.sky === 0, `${w} existing nether sky expected 0, got ${y320.sky}/${y2000.sky}`)
      }
      // Place high-altitude stone + torch at Y=1999 in existing chunk (0,0) and verify lighting propagates cleanly
      await p4.cmdAndWait(`heightprobe fill ${w} 4 1998 4 4 1998 4 STONE HIGH_BASE`, `HPROBE_FILL tag=HIGH_BASE world=${w}`)
      await p4.cmdAndWait(`heightprobe fill ${w} 4 1999 4 4 1999 4 TORCH HIGH_TORCH`, `HPROBE_FILL tag=HIGH_TORCH world=${w}`)
      await delay(1000)
      const htOut = await p4.cmdAndWait(`heightprobe block ${w} 4 1999 4 P4_EX_HTORCH`, `HPROBE_BLK tag=P4_EX_HTORCH world=${w}`)
      const ht = parseBlockProbe(htOut, 'P4_EX_HTORCH', w)
      assert(ht.blk === 14, `${w} existing chunk Y=1999 torch expected blk=14, got ${ht.blk}`)
      p4Results.existingChunks[w] = { marker: marker.type, dark, torch, y320, y2000, highTorch: ht }

      // New chunk (60,60): never generated before expansion!
      const newOut = await p4.cmdAndWait(`heightprobe chunk ${w} 60 60 P4_NEW60`, `HPROBE_CHUNK tag=P4_NEW60 world=${w}`)
      const newY320 = parseChunkSky(newOut, 'P4_NEW60', w, 320)
      const newY2000 = parseChunkSky(newOut, 'P4_NEW60', w, 2000)
      if (expectSky) {
        assert(newY320.sky === 15 && newY2000.sky === 15, `${w} NEW chunk open sky expected 15, got ${newY320.sky}/${newY2000.sky}`)
      } else {
        assert(newY320.sky === 0 && newY2000.sky === 0, `${w} NEW nether chunk sky expected 0, got ${newY320.sky}/${newY2000.sky}`)
      }
      await p4.cmdAndWait(`heightprobe fill ${w} 968 1998 968 968 1998 968 STONE NEW_BASE`, `HPROBE_FILL tag=NEW_BASE world=${w}`)
      await p4.cmdAndWait(`heightprobe fill ${w} 968 1999 968 968 1999 968 TORCH NEW_TORCH`, `HPROBE_FILL tag=NEW_TORCH world=${w}`)
      await delay(1000)
      const nhtOut = await p4.cmdAndWait(`heightprobe block ${w} 968 1999 968 P4_NEW_HTORCH`, `HPROBE_BLK tag=P4_NEW_HTORCH world=${w}`)
      const nht = parseBlockProbe(nhtOut, 'P4_NEW_HTORCH', w)
      assert(nht.blk === 14, `${w} NEW chunk Y=1999 torch expected blk=14, got ${nht.blk}`)
      p4Results.newChunks[w] = { newY320, newY2000, highTorch: nht }
    }

    // Real Mineflayer client check on existing chunk (0,0) in Overworld!
    const bot = await connectBot('LightClient', port)
    try {
      p4.send('op LightClient')
      p4.send('gamemode creative LightClient')
      p4.send('tp LightClient 12.5 201 8.5')
      await waitFor(() => Math.abs(bot.entity.position.y - 201) < 3, 'LightClient teleported to existing chunk', 15000)
      await waitFor(() => bot.blockAt(new Vec3(12, 199, 8))?.name === 'diamond_block', 'LightClient sees existing diamond marker', 15000)
      const chunkState = await waitFor(() => bot._wireLight.get('0,0'), 'wire map_chunk (0,0) received by client', 10000)
      await delay(500)
      const wireSkyAboveTorch = readStoredWireLight(chunkState, -64, true, 12, 201, 8)
      const wireBlkTorch = readStoredWireLight(chunkState, -64, false, 12, 200, 8)
      const wireDarkSky = readStoredWireLight(chunkState, -64, true, 8, 200, 8)
      const wireDarkBlk = readStoredWireLight(chunkState, -64, false, 8, 200, 8)
      assert(wireSkyAboveTorch === 15, `Client wire skyLight at (12,201,8) expected 15, got ${wireSkyAboveTorch}`)
      assert(wireBlkTorch === 14, `Client wire blockLight at torch (12,200,8) expected 14, got ${wireBlkTorch}`)
      assert(wireDarkSky === 0 && wireDarkBlk === 0, `Client wire darkbox expected 0/0, got ${wireDarkSky}/${wireDarkBlk}`)
      p4Results.clientOverworldExisting = {
        wireSkyAboveTorch, wireBlkTorch, wireDarkSky, wireDarkBlk,
        skySectionsTracked: chunkState.sky.size,
        blockSectionsTracked: chunkState.block.size
      }
    } finally { bot.quit() }

    p4.send('save-all')
    await delay(2000)
  } finally { await p4.stop() }
  report.checks.phase4V202ActiveLighting = p4Results

  // Phase 5: Corrupt saved chunk (0,0) lighting to pitch-black (all 0x00) in all 3 dims, verify it loads dark
  // (both server-side and live client wire), then recover via player `/whl relight 4` + console `/whl relight all`
  // with live client update_light verification and ZERO block loss, plus invalid YAML `/whl reload` protection!
  const corrupted = {}
  for (const [w, rel] of [
    ['world', 'world/dimensions/minecraft/overworld/region/r.0.0.mca'],
    ['world_nether', 'world/dimensions/minecraft/the_nether/region/r.0.0.mca'],
    ['world_the_end', 'world/dimensions/minecraft/the_end/region/r.0.0.mca']
  ]) {
    corrupted[w] = corruptChunkLightInMca(path.join(lab, rel), 0, 0)
  }

  const p5 = await startServer('p5-relight-recovery')
  const recovery = { corrupted, beforeRelight: {}, afterRelight: {} }
  try {
    // 1) Confirm chunks actually loaded with broken/zeroed light before /whl relight
    for (const [w, boxY] of [['world', 200], ['world_nether', 100], ['world_the_end', 100]]) {
      const beforeTorchOut = await p5.cmdAndWait(`heightprobe block ${w} 12 ${boxY} 8 P5_PRE_TORCH`, `HPROBE_BLK tag=P5_PRE_TORCH world=${w}`)
      const preTorch = parseBlockProbe(beforeTorchOut, 'P5_PRE_TORCH', w)
      assert(preTorch.type === 'TORCH' && preTorch.blk === 0, `Expected corrupted pitch-black torch (blk=0) in ${w} before relight, got blk=${preTorch.blk}`)
      if (w !== 'world_nether') {
        // Neighbor chunk (1,0) bleeds across the border via checkChunkEdges (15 - 4 = 11), so sky is visibly degraded (<15).
        assert(preTorch.sky < 15, `Expected corrupted sky (<15) in ${w} before relight, got sky=${preTorch.sky}`)
      }
      recovery.beforeRelight[w] = preTorch
    }

    // 2) Connect a live client BEFORE relighting, confirm it sees the corrupted dark chunk on the wire,
    //    run player `/whl relight 4` in-game, and assert it receives live `update_light` WITHOUT reconnecting!
    const rbot = await connectBot('RelightClient', port)
    try {
      p5.send('op RelightClient')
      p5.send('gamemode creative RelightClient')
      p5.send('tp RelightClient 12.5 201 8.5')
      await waitFor(() => Math.abs(rbot.entity.position.y - 201) < 3, 'RelightClient teleported to corrupted chunk', 15000)
      await waitFor(() => rbot.blockAt(new Vec3(12, 199, 8))?.name === 'diamond_block', 'RelightClient sees diamond marker', 15000)
      const preState = await waitFor(() => rbot._wireLight.get('0,0'), 'RelightClient received corrupted chunk (0,0)', 10000)
      await delay(500)
      const preWireSky = readStoredWireLight(preState, -64, true, 12, 201, 8)
      const preWireBlk = readStoredWireLight(preState, -64, false, 12, 200, 8)
      assert(preWireBlk === 0 && preWireSky < 15, `Expected RelightClient to see corrupted dark wire light (blk=0, sky<15), got sky=${preWireSky} blk=${preWireBlk}`)

      const updatesBefore = preState.updates
      const chatMsgs = []
      rbot.on('messagestr', msg => chatMsgs.push(msg))
      rbot.chat('/whl relight 4')
      await waitFor(() => {
        const st = rbot._wireLight.get('0,0')
        if (!st || st.updates <= updatesBefore) return false
        return readStoredWireLight(st, -64, true, 12, 201, 8) === 15 && readStoredWireLight(st, -64, false, 12, 200, 8) === 14
      }, 'RelightClient received live update_light restoring sky=15 and blk=14 without reconnecting', 20000)
      await waitFor(
        () => chatMsgs.some(m => /Relit \d+ loaded chunks in world \(/.test(m)),
        'RelightClient received completion chat message for /whl relight 4',
        20000
      )

      const postState = rbot._wireLight.get('0,0')
      recovery.liveClientRelight = {
        before: { sky: preWireSky, blk: preWireBlk },
        after: {
          sky: readStoredWireLight(postState, -64, true, 12, 201, 8),
          blk: readStoredWireLight(postState, -64, false, 12, 200, 8)
        },
        updateLightPacketsReceived: postState.updates - updatesBefore,
        playerChatCompletion: chatMsgs.find(m => /Relit \d+ loaded chunks in world \(/.test(m))
      }
    } finally { rbot.quit() }

    // 3) Run `/whl relight all` from console to relight Nether & End (and confirm Overworld relight is idempotent)
    const beforeAllIdx = p5.log.length
    p5.send('whl relight all')
    await waitFor(
      () => {
        const slice = p5.log.slice(beforeAllIdx)
        return /Relit \d+ loaded chunks in world \(/.test(slice)
          && /Relit \d+ loaded chunks in world_nether \(/.test(slice)
          && /Relit \d+ loaded chunks in world_the_end \(/.test(slice)
      },
      'all 3 worlds completed /whl relight all',
      20000
    )
    await delay(1000)

    // 4) Assert lighting fully restored AND blocks/markers 100% preserved across all 3 dims!
    for (const [w, boxY, expectSky] of [['world', 200, true], ['world_nether', 100, false], ['world_the_end', 100, true]]) {
      const postTorchOut = await p5.cmdAndWait(`heightprobe block ${w} 12 ${boxY} 8 P5_POST_TORCH`, `HPROBE_BLK tag=P5_POST_TORCH world=${w}`)
      const postTorch = parseBlockProbe(postTorchOut, 'P5_POST_TORCH', w)
      assert(postTorch.type === 'TORCH' && postTorch.blk === 14, `${w} torch after /whl relight expected blk=14, got ${postTorch.blk}`)
      assert(postTorch.sky === (expectSky ? 15 : 0), `${w} sky after /whl relight expected ${expectSky ? 15 : 0}, got ${postTorch.sky}`)
      const postDarkOut = await p5.cmdAndWait(`heightprobe block ${w} 8 ${boxY} 8 P5_POST_DARK`, `HPROBE_BLK tag=P5_POST_DARK world=${w}`)
      const postDark = parseBlockProbe(postDarkOut, 'P5_POST_DARK', w)
      assert(postDark.sky === 0 && postDark.blk === 0, `${w} darkbox after /whl relight expected 0/0, got ${postDark.sky}/${postDark.blk}`)
      const postMarkerOut = await p5.cmdAndWait(`heightprobe block ${w} 12 ${boxY - 1} 8 P5_POST_MARKER`, `HPROBE_BLK tag=P5_POST_MARKER world=${w}`)
      const postMarker = parseBlockProbe(postMarkerOut, 'P5_POST_MARKER', w)
      assert(postMarker.type === 'DIAMOND_BLOCK', `${w} marker lost during relight!`)
      const postHighOut = await p5.cmdAndWait(`heightprobe block ${w} 4 1999 4 P5_POST_HIGH`, `HPROBE_BLK tag=P5_POST_HIGH world=${w}`)
      const postHigh = parseBlockProbe(postHighOut, 'P5_POST_HIGH', w)
      assert(postHigh.type === 'TORCH' && postHigh.blk === 14, `${w} high-Y torch lost or unlit after relight: ${JSON.stringify(postHigh)}`)
      recovery.afterRelight[w] = { postTorch, postDark, marker: postMarker.type, postHigh }
    }

    // 5) Test invalid YAML protection in /whl reload (must not corrupt live getConfig)
    const cfgPath = path.join(lab, 'plugins/WorldHeightLimit/config.yml')
    const validCfg = await fsp.readFile(cfgPath, 'utf8')
    try {
      await fsp.writeFile(cfgPath, validCfg + '\nbroken: [unclosed\n', 'utf8')
      const badReload = await p5.cmdAndWait('whl reload', 'Config reload failed (invalid YAML)', 10000)
      assert(!badReload.includes('config reloaded'), 'Broken YAML must not report reload success')
      const statusAfterBadReload = await p5.cmdAndWait('whl status', 'Global target max Y:', 10000)
      assert(statusAfterBadReload.includes('2031'), `Live config must stay intact after invalid YAML reload, got:\n${statusAfterBadReload}`)
    } finally {
      await fsp.writeFile(cfgPath, validCfg, 'utf8')
    }
    recovery.invalidYamlReloadGuard = 'PASS'

    const errors = p5.linesMatching(/\bERROR\b|Exception:|ArrayIndexOutOfBounds/i)
    assert(errors.length === 0, `Unexpected server errors in Phase 5:\n${errors.join('\n')}`)
  } finally { await p5.stop() }

  report.checks.phase5RelightRecovery = recovery
  report.status = 'PASS'
}

main().catch(err => {
  report.status = 'FAIL'
  report.error = err.stack || String(err)
  process.exitCode = 1
}).finally(async () => {
  report.finishedAt = new Date().toISOString()
  await fsp.mkdir(lab, { recursive: true })
  await fsp.writeFile(reportPath, JSON.stringify(report, null, 2) + os.EOL)
  process.stdout.write(JSON.stringify({ status: report.status, report: reportPath, error: report.error }, null, 2) + '\n')
})
