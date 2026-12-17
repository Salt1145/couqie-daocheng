#!/usr/bin/env node
'use strict';
/**
 * 固件通用 patch 工具（libfw-*.so）
 *
 * ═══════════════════════════════════════════════════════════════
 *  设计原则（项目要求）
 * ═══════════════════════════════════════════════════════════════
 *  1) **弄之前必须备份** —— 首次把原件拷到 fw-backups/<f>.orig，
 *     之后每次改动前再存一份带时间戳的快照。原件永远不动。
 *  2) **通用** —— patch 定义集中在下面 PATCHES 表里，加新 patch 只要加一条；
 *     不需要每次写新脚本。
 *  3) **安全** ——
 *       · 等长替换（长度变了直接拒绝，不然 ELF 里后面的东西全错位）
 *       · 唯一性校验（匹配到 0 处或多处都拒绝，宁可不动）
 *       · 幂等（已打过就跳过，重复跑不会叠加）
 *       · 改完校验 md5 并打印
 *
 * ═══════════════════════════════════════════════════════════════
 *  用法
 * ═══════════════════════════════════════════════════════════════
 *    node tools/patch-fw.js list                 列出所有 patch
 *    node tools/patch-fw.js status               看每个固件打了哪些
 *    node tools/patch-fw.js apply <name>         给所有固件打
 *    node tools/patch-fw.js apply <name> 388 349 只给指定固件打
 *    node tools/patch-fw.js revert <name>        回滚某个 patch
 *    node tools/patch-fw.js restore <fw>         把某固件恢复到原件
 *
 * ⚠ 按项目铁律：**只做逻辑级等长替换，绝不动 ELF 结构**
 *   （不改 e_entry / p_vaddr / 段布局 / 重定位表 —— 那是会炸的做法）
 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const PROJ = path.resolve(__dirname, '..');
const LIBDIR = path.join(PROJ, 'jniLibs', 'armeabi-v7a');
const BKDIR = path.join(PROJ, 'fw-backups');

// ═══════════════════════════════════════════════════════════════
//  PATCH 定义表 —— 加新 patch 就在这里加一条
// ═══════════════════════════════════════════════════════════════
//
//  每条 patch：
//    desc    说明
//    why     为什么要这么做（给以后的人看）
//    rules   替换规则数组，每条 { find, replace }
//            ⚠ find 和 replace **必须等长**（字节数相同）
//            也支持代码字节补丁：{ hexFind: '000a', hexReplace: '000e', at: 0x40710 }
//            —— 给了 at 就按**文件偏移**改（代码补丁专用），不再做唯一性搜索；
//               hexVerify 用同一偏移处的期望字节判断"是否已打过"。
//    verify  可选：打过之后应该能找到的字符串（用于判断"已经打过"）
//    only    可选：只对这些固件代号生效（如 ['388']），防止误伤别的型号
//
const PATCHES = {

};

// ═══════════════════════════════════════════════════════════════
//  工具函数
// ═══════════════════════════════════════════════════════════════

/** '0a00 1234' / '0a001234' → Buffer（忽略空格和 0x） */
function hexToBuf(s) {
    const clean = String(s).replace(/[^0-9a-fA-F]/g, '');
    if (clean.length % 2) throw new Error('十六进制串长度必须是偶数: ' + s);
    return Buffer.from(clean, 'hex');
}

/** 这条规则是不是代码字节补丁（带 at 偏移） */
function isHexRule(r) { return typeof r.at === 'number'; }

function md5(buf) {
    return crypto.createHash('md5').update(buf).digest('hex');
}

function listFirmwares() {
    if (!fs.existsSync(LIBDIR)) return [];
    return fs.readdirSync(LIBDIR)
        .filter(f => /^libfw-.*\.so$/.test(f))
        .sort();
}

function fwPath(f) { return path.join(LIBDIR, f); }
function origPath(f) { return path.join(BKDIR, f + '.orig'); }

/** 首次使用前把原件存一份（只存一次，之后永远以它为准）。 */
function ensureBackup(f) {
    fs.mkdirSync(BKDIR, { recursive: true });
    const op = origPath(f);
    if (!fs.existsSync(op)) {
        fs.copyFileSync(fwPath(f), op);
        console.log('  📦 首次备份原件 → ' + path.relative(PROJ, op));
        return true;
    }
    return false;
}

/** 每次改动前存一份快照（带时间戳），方便事后追溯。 */
function snapshot(f, tag) {
    fs.mkdirSync(BKDIR, { recursive: true });
    const ts = new Date().toISOString().replace(/[:.]/g, '-').slice(0, 19);
    const dst = path.join(BKDIR, f + '.' + ts + '.' + tag + '.bak');
    fs.copyFileSync(fwPath(f), dst);
    console.log('  💾 快照 → ' + path.basename(dst));
    return dst;
}

/** 数一个 Buffer 里 needle 出现的次数。 */
function countOf(buf, needle) {
    const n = Buffer.from(needle, 'utf8');
    let c = 0, off = 0, q;
    while ((q = buf.indexOf(n, off)) >= 0) { c++; off = q + 1; }
    return c;
}

/** 固件代号：libfw-388.so → 388 */
function fwCode(f) { return f.replace(/^libfw-/, '').replace(/\.so$/, ''); }

// ═══════════════════════════════════════════════════════════════
//  命令实现
// ═══════════════════════════════════════════════════════════════

function cmdList() {
    console.log('可用 patch：\n');
    for (const name of Object.keys(PATCHES)) {
        const p = PATCHES[name];
        console.log('  ' + name);
        console.log('    说明: ' + p.desc);
        console.log('    规则: ' + p.rules.length + ' 条'
            + (p.only ? '   仅适用: libfw-' + p.only.join('.so / libfw-') + '.so' : ''));
        for (const r of p.rules) {
            if (isHexRule(r)) {
                const fl = hexToBuf(r.hexFind).length, rl = hexToBuf(r.hexReplace).length;
                if (fl !== rl) console.log('    ⚠ 字节长度不等（这条会被跳过）: @0x' + r.at.toString(16));
                continue;
            }
            if (r.find.length !== r.replace.length) {
                console.log('    ⚠ 规则长度不等（这条会被跳过）: ' + r.find);
            }
        }
        console.log('');
    }
}

/** 某条 patch 在这个固件上是否已经打过（同时支持字符串规则和代码字节规则） */
function isApplied(buf, p) {
    const hasStr = (p.verify || []).length > 0;
    const hasHex = (p.hexVerify || []).length > 0;
    if (!hasStr && !hasHex) {
        // 没写 verify 就靠最后的 replace 反推
        return p.rules.every(r => isHexRule(r)
            ? buf.slice(r.at, r.at + hexToBuf(r.hexReplace).length)
                 .equals(hexToBuf(r.hexReplace))
            : countOf(buf, r.replace) > 0);
    }
    const strOk = hasStr ? p.verify.every(v => countOf(buf, v) > 0) : true;
    const hexOk = hasHex ? p.hexVerify.every(h =>
        buf.slice(h.at, h.at + hexToBuf(h.bytes).length)
           .equals(hexToBuf(h.bytes))) : true;
    // 两边都写了就都要满足；只写一边看那一边
    return strOk && hexOk;
}

function cmdStatus() {
    const fws = listFirmwares();
    if (!fws.length) { console.log('没找到固件：' + LIBDIR); return; }
    console.log('固件状态（✓ = 已打，· = 未打）：\n');
    const names = Object.keys(PATCHES);
    for (const f of fws) {
        const buf = fs.readFileSync(fwPath(f));
        const marks = names.map(n => {
            const p = PATCHES[n];
            if (p.only && !p.only.includes(fwCode(f))) return ' - ';  // 不适用
            return isApplied(buf, p) ? ' ✓ ' : ' · ';
        });
        console.log('  ' + f.padEnd(20) + marks.join(''));
    }
    console.log('\n图例: ' + names.map((n, i) => i + '=' + n).join('  '));
    console.log('      -  = 该 patch 不适用于这个固件');
    console.log('\n备份目录: ' + path.relative(PROJ, BKDIR));
}

function applyOne(f, patchName, p) {
    ensureBackup(f);
    // only 限定：防止把按某型号测出的代码偏移打到别的固件上
    if (p.only && !p.only.includes(fwCode(f))) {
        console.log('  -  ' + f + ' 不在 only 名单，跳过（该 patch 只适用于 ' + p.only.join(',') + '）');
        return 'skip';
    }
    const buf = fs.readFileSync(fwPath(f));
    const before = md5(buf);

    // 已经打过？
    if (isApplied(buf, p)) {
        console.log('  ⏭  ' + f + ' 已经打过 ' + patchName + '，跳过');
        return 'skip';
    }

    // 逐条规则处理
    let applied = 0, skipped = 0;
    const out = Buffer.from(buf);   // 拷贝一份改
    for (const r of p.rules) {

        // ── 代码字节补丁（带 at 偏移）───────────────────────────
        if (isHexRule(r)) {
            const fbuf = hexToBuf(r.hexFind);
            const rbuf = hexToBuf(r.hexReplace);
            if (fbuf.length !== rbuf.length) {
                console.log('  ✗ ' + f + ' 字节长度不等，拒绝: @0x' + r.at.toString(16));
                return 'fail';
            }
            if (r.at + fbuf.length > buf.length) {
                console.log('  ✗ ' + f + ' 偏移越界: @0x' + r.at.toString(16));
                return 'fail';
            }
            const cur = buf.slice(r.at, r.at + fbuf.length);
            if (cur.equals(rbuf)) {
                console.log('  -  ' + f + ' @0x' + r.at.toString(16) + ' 已经是目标字节，跳过');
                skipped++; continue;
            }
            if (!cur.equals(fbuf)) {
                // 原字节对不上 → 说明这固件不是这个版本，绝不能盲改
                console.log('  ✗ ' + f + ' @0x' + r.at.toString(16) + ' 原字节是 '
                    + cur.toString('hex') + '，期望 ' + fbuf.toString('hex') + '，拒绝改');
                return 'fail';
            }
            rbuf.copy(out, r.at);
            applied++;
            console.log('  ✓ ' + f + ' 代码 @0x' + r.at.toString(16) + ' '
                + fbuf.toString('hex') + ' → ' + rbuf.toString('hex')
                + (r.note ? '   (' + r.note + ')' : ''));
            continue;
        }

        // ── 原本的字符串等长替换 ─────────────────────────────────
        if (r.find.length !== r.replace.length) {
            console.log('  ✗ ' + f + ' 规则长度不等，拒绝: ' + r.find);
            return 'fail';
        }
        const n = countOf(buf, r.find);
        const nRep = countOf(buf, r.replace);
        if (n === 0) {
            // 已经替换过？
            if (nRep > 0) { skipped++; continue; }
            // 可选规则（有些老固件没这条）
            if ((p.optionalRules || []).includes(r.find)) {
                console.log('  -  ' + f + ' 没有这条（可选，跳过）: ' + r.find.slice(0, 30));
                skipped++;
                continue;
            }
            console.log('  ✗ ' + f + ' 找不到: ' + r.find);
            return 'fail';
        }
        if (n > 1) {
            console.log('  ✗ ' + f + ' 匹配到 ' + n + ' 处（不唯一，拒绝改）: ' + r.find);
            return 'fail';
        }
        // 唯一匹配 → 等长替换
        const fbuf = Buffer.from(r.find, 'utf8');
        const rbuf = Buffer.from(r.replace, 'utf8');
        const at = out.indexOf(fbuf);
        rbuf.copy(out, at);
        applied++;
        console.log('  ✓ ' + f + ' 替换 @0x' + at.toString(16) + ': ' + r.find.slice(0, 28) + '…');
    }

    if (applied === 0 && skipped > 0) {
        console.log('  ⏭  ' + f + ' 无需改动');
        return 'skip';
    }

    // 长度必须不变（ELF 内部偏移全靠这个）
    if (out.length !== buf.length) {
        console.log('  ✗ ' + f + ' 长度变了，拒绝写入！');
        return 'fail';
    }

    snapshot(f, patchName);
    fs.writeFileSync(fwPath(f), out);
    const after = md5(out);
    console.log('  ✅ ' + f + ' 已写入  md5 ' + before.slice(0, 8) + ' → ' + after.slice(0, 8)
                + '  长度 ' + out.length + '（不变）');
    return 'ok';
}

function cmdApply(patchName, only) {
    const p = PATCHES[patchName];
    if (!p) { console.log('没有这个 patch: ' + patchName); return; }
    console.log('=== 应用 patch: ' + patchName + ' ===');
    console.log(p.desc + '\n');

    let fws = listFirmwares();
    if (only && only.length) {
        fws = fws.filter(f => only.some(c => fwCode(f) === c || f === c));
        if (!fws.length) { console.log('指定的固件都不存在'); return; }
    }

    const stat = { ok: 0, skip: 0, fail: 0 };
    for (const f of fws) {
        const r = applyOne(f, patchName, p);
        stat[r] = (stat[r] || 0) + 1;
    }
    console.log('\n汇总: 成功 ' + stat.ok + ' / 跳过 ' + stat.skip + ' / 失败 ' + stat.fail);
    if (stat.fail) {
        console.log('⚠ 有失败的（那些文件没被改动，原件安全）');
        process.exitCode = 1;
    }
}

function cmdRevert(patchName) {
    const p = PATCHES[patchName];
    if (!p) { console.log('没有这个 patch: ' + patchName); return; }
    console.log('=== 回滚 patch: ' + patchName + ' ===\n');
    let n = 0;
    for (const f of listFirmwares()) {
        const buf = fs.readFileSync(fwPath(f));
        let touched = false;
        const out = Buffer.from(buf);
        for (const r of p.rules) {

            // 代码字节补丁：按偏移反向写回
            if (isHexRule(r)) {
                const fbuf = hexToBuf(r.hexFind);
                const rbuf = hexToBuf(r.hexReplace);
                if (buf.slice(r.at, r.at + rbuf.length).equals(rbuf)) {
                    fbuf.copy(out, r.at);
                    touched = true;
                    console.log('  ✓ ' + f + ' 代码 @0x' + r.at.toString(16) + ' '
                        + rbuf.toString('hex') + ' → ' + fbuf.toString('hex'));
                }
                continue;
            }

            const nRep = countOf(buf, r.replace);
            if (nRep === 1) {
                // 把 replace 换回 find
                const at = out.indexOf(Buffer.from(r.replace, 'utf8'));
                Buffer.from(r.find, 'utf8').copy(out, at);
                touched = true;
            } else if (nRep > 1) {
                console.log('  ✗ ' + f + ' 反向匹配到 ' + nRep + ' 处，跳过');
                continue;
            }
        }
        if (!touched) continue;
        if (out.length !== buf.length) { console.log('  ✗ ' + f + ' 长度异常，跳过'); continue; }
        snapshot(f, patchName + '-revert');
        fs.writeFileSync(fwPath(f), out);
        console.log('  ✅ ' + f + ' 已回滚  md5 ' + md5(buf).slice(0, 8) + ' → ' + md5(out).slice(0, 8));
        n++;
    }
    console.log('\n回滚了 ' + n + ' 个固件');
}

function cmdRestore(fw) {
    const f = listFirmwares().find(x => fwCode(x) === fw || x === fw);
    if (!f) { console.log('找不到固件: ' + fw); return; }
    const op = origPath(f);
    if (!fs.existsSync(op)) { console.log('没有原件备份: ' + op); return; }
    snapshot(f, 'restore');
    fs.copyFileSync(op, fwPath(f));
    console.log('✅ ' + f + ' 已恢复到原件  md5 ' + md5(fs.readFileSync(fwPath(f))));
}

// ═══════════════════════════════════════════════════════════════
//  入口
// ═══════════════════════════════════════════════════════════════
const [, , cmd, ...rest] = process.argv;

switch (cmd) {
    case 'list':    cmdList(); break;
    case 'status':  cmdStatus(); break;
    case 'apply':
        if (!rest[0]) { console.log('用法: apply <patch名> [固件代号...]'); break; }
        cmdApply(rest[0], rest.slice(1)); break;
    case 'revert':
        if (!rest[0]) { console.log('用法: revert <patch名>'); break; }
        cmdRevert(rest[0]); break;
    case 'restore':
        if (!rest[0]) { console.log('用法: restore <固件代号，如 388>'); break; }
        cmdRestore(rest[0]); break;
    default:
        console.log('固件通用 patch 工具\n');
        console.log('  node tools/patch-fw.js list              列出所有 patch');
        console.log('  node tools/patch-fw.js status            看固件打了哪些 patch');
        console.log('  node tools/patch-fw.js apply <name>      打 patch（自动备份）');
        console.log('  node tools/patch-fw.js apply <name> 388  只给指定固件打');
        console.log('  node tools/patch-fw.js revert <name>     回滚');
        console.log('  node tools/patch-fw.js restore 388       恢复某固件原件');
        console.log('\n备份目录: ' + path.relative(PROJ, BKDIR));
}
