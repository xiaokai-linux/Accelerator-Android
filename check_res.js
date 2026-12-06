// Android 资源引用完整性检查（无 Android SDK 也能跑）
// 用法：node check_res.js
//
// 检查内容：
//   1. 所有 XML 里 @style/X 是否在 values/*.xml 中定义（含 Theme 父样式是否存在）
//   2. 所有 @color/X 是否定义（且 values-night 不能只定义不存在的颜色）
//   3. 所有 @string/X 是否定义
//   4. 所有 @drawable/X、@mipmap/X、@layout/X 是否有对应文件
//   5. Kotlin 里 R.xxx.Y 是否都存在
//   6. 同名 style 是否重复定义（会互相覆盖且不报错，属隐患）

const fs = require('fs');
const path = require('path');

const RES = path.join(__dirname, 'app', 'src', 'main', 'res');
const KOTLIN = path.join(__dirname, 'app', 'src', 'main', 'java');

const errors = [];
const warns = [];

// ---------- 收集定义 ----------
const definedStyles = new Map(); // name -> [files]
const definedColors = new Set();
const definedStrings = new Set();
const definedLayouts = new Set();
const definedDrawables = new Set();
const definedMipmaps = new Set();
const definedIds = new Set();

function walk(dir, ext, out) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const p = path.join(dir, e.name);
    if (e.isDirectory()) walk(p, ext, out);
    else if (e.name.endsWith(ext)) out.push(p);
  }
  return out;
}

const valueFiles = walk(path.join(RES, 'values'), '.xml', [])
  .concat(fs.existsSync(path.join(RES, 'values-night')) ? walk(path.join(RES, 'values-night'), '.xml', []) : []);

const isNight = (f) => f.includes('values-night');

for (const f of valueFiles) {
  const xml = fs.readFileSync(f, 'utf8');
  // style 定义
  for (const m of xml.matchAll(/<style\s+name="([^"]+)"/g)) {
    const n = m[1];
    if (!definedStyles.has(n)) definedStyles.set(n, []);
    definedStyles.get(n).push(path.relative(RES, f));
  }
  // color / string
  for (const m of xml.matchAll(/<color\s+name="([^"]+)"/g)) {
    if (!isNight(f)) definedColors.add(m[1]);
  }
  for (const m of xml.matchAll(/<string\s+name="([^"]+)"/g)) {
    if (!isNight(f)) definedStrings.add(m[1]);
  }
}

// ---------- 收集布局/drawable/mipmap 文件 ----------
const allResXml = walk(RES, '.xml', []);
for (const f of allResXml) {
  const rel = path.relative(RES, f).replace(/\\/g, '/');
  const base = path.basename(f, '.xml');
  if (rel.startsWith('layout/')) definedLayouts.add(base);
  if (rel.startsWith('drawable/')) definedDrawables.add(base);
  if (rel.startsWith('mipmap')) definedMipmaps.add(base);
  // id 定义
  const xml = fs.readFileSync(f, 'utf8');
  for (const m of xml.matchAll(/@\+id\/(\w+)/g)) definedIds.add(m[1]);
}

// ---------- 检查 XML 里的引用 ----------
// 由 AndroidX / Material 库提供的资源，不在本工程定义，属正常引用
const LIB_STYLE_PREFIX = [
  'Widget.Material3.', 'Widget.MaterialComponents.', 'Widget.AppCompat.',
  'Widget.Material.', 'ThemeOverlay.', 'TextAppearance.',
];
const LIB_STRING = [
  'appbar_scrolling_view_behavior', // CoordinatorLayout 库提供
];
const isLibStyle = (n) => LIB_STYLE_PREFIX.some(p => n.startsWith(p));
const isLibString = (n) => LIB_STRING.includes(n);

for (const f of allResXml) {
  const xml = fs.readFileSync(f, 'utf8');
  const rel = path.relative(RES, f);
  for (const m of xml.matchAll(/@style\/([A-Za-z0-9_.]+)/g)) {
    const n = m[1];
    if (definedStyles.has(n) || isLibStyle(n)) continue;
    errors.push(`[style] ${rel}: @style/${n} 未定义`);
  }
  for (const m of xml.matchAll(/@color\/([A-Za-z0-9_]+)/g)) {
    if (!definedColors.has(m[1])) errors.push(`[color] ${rel}: @color/${m[1]} 未定义`);
  }
  for (const m of xml.matchAll(/@string\/([A-Za-z0-9_]+)/g)) {
    if (!definedStrings.has(m[1]) && !isLibString(m[1])) {
      errors.push(`[string] ${rel}: @string/${m[1]} 未定义`);
    }
  }
  for (const m of xml.matchAll(/@drawable\/([A-Za-z0-9_.]+)/g)) {
    if (!definedDrawables.has(m[1])) errors.push(`[drawable] ${rel}: @drawable/${m[1]} 不存在`);
  }
  for (const m of xml.matchAll(/@mipmap\/([A-Za-z0-9_.]+)/g)) {
    if (!definedMipmaps.has(m[1])) errors.push(`[mipmap] ${rel}: @mipmap/${m[1]} 不存在`);
  }
  for (const m of xml.matchAll(/@layout\/([A-Za-z0-9_]+)/g)) {
    if (!definedLayouts.has(m[1])) errors.push(`[layout] ${rel}: @layout/${m[1]} 不存在`);
  }
}

// ---------- Theme 父样式检查 ----------
for (const [name, files] of definedStyles) {
  if (!name.startsWith('Theme')) continue;
  for (const file of files) {
    const xml = fs.readFileSync(path.join(RES, file), 'utf8');
    const re = new RegExp('<style\\s+name="' + name.replace(/\./g, '\\.') + '"\\s+parent="([^"]+)"');
    const m = xml.match(re);
    if (!m) continue;
    const parent = m[1];
    // 系统/库提供的父主题不在本工程里定义，跳过
    const libParents = [
      'Theme.Material3', 'Theme.MaterialComponents', 'Theme.AppCompat', 'android:Theme',
      'Theme.MaterialComponents.', 'Widget.Material3', 'Widget.MaterialComponents',
    ];
    if (libParents.some(p => parent.startsWith(p))) continue;
    if (!definedStyles.has(parent)) {
      errors.push(`[theme] ${file}: ${name} 的父样式 ${parent} 未定义`);
    }
  }
}

// ---------- 检查 Kotlin 里的 R 引用 ----------
const ktFiles = walk(KOTLIN, '.kt', []);
for (const f of ktFiles) {
  const src = fs.readFileSync(f, 'utf8');
  const rel = path.basename(f);
  for (const m of src.matchAll(/\bR\.(string|color|layout|drawable|mipmap|id|style)\.(\w+)/g)) {
    const kind = m[1], name = m[2];
    let ok = true;
    if (kind === 'string') ok = definedStrings.has(name);
    else if (kind === 'color') ok = definedColors.has(name);
    else if (kind === 'layout') ok = definedLayouts.has(name);
    else if (kind === 'drawable') ok = definedDrawables.has(name);
    else if (kind === 'mipmap') ok = definedMipmaps.has(name);
    else if (kind === 'id') ok = definedIds.has(name);
    else if (kind === 'style') ok = definedStyles.has(name);
    if (!ok) errors.push(`[kotlin] ${rel}: R.${kind}.${name} 未定义`);
  }
}

// ---------- 重复 style 定义 ----------
for (const [name, files] of definedStyles) {
  if (files.length > 1) warns.push(`[重复] style "${name}" 定义了 ${files.length} 次：${files.join(', ')}`);
}

// ---------- 输出 ----------
console.log('=== 资源统计 ===');
console.log(`style: ${definedStyles.size}  color: ${definedColors.size}  string: ${definedStrings.size}`);
console.log(`layout: ${definedLayouts.size}  drawable: ${definedDrawables.size}  mipmap: ${definedMipmaps.size}  id: ${definedIds.size}`);
console.log('');
if (errors.length === 0) {
  console.log('✅ 未发现未定义的资源引用');
} else {
  console.log(`❌ 发现 ${errors.length} 处未定义引用：`);
  for (const e of errors) console.log('  ' + e);
}
if (warns.length) {
  console.log('');
  console.log(`⚠ ${warns.length} 条提示：`);
  for (const w of warns) console.log('  ' + w);
}
process.exitCode = errors.length ? 1 : 0;
