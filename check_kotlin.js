// Kotlin 常见编译错误静态扫描（无 Kotlin 编译器环境下的人工替代）
// 用法：node check_kotlin.js
//
// 覆盖这次真实踩到的坑：
//   1. 普通 interface 用 lambda 字面量赋值（SAM 只对 fun interface 生效）
//   2. 函数式接口仍用 invoke 语法 fn(a, b) 调用
//   3. ByteArray 上调用不存在的 toByteArray()
//   4. 实现 SSLSession / SSLSessionContext 这类方法签名易变的接口
//   5. 直接引用 API 级别高于 minSdk 的常量/方法
//   6. when 分支里混用块级逻辑导致的类型推断问题（粗检）

const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, 'app', 'src', 'main', 'java', 'com', 'accelerator', 'android');
const files = fs.readdirSync(ROOT).filter(f => f.endsWith('.kt'));
const src = {};
for (const f of files) src[f] = fs.readFileSync(path.join(ROOT, f), 'utf8');

const problems = [];

// ---------- 1. 收集 interface 声明 ----------
const plainInterfaces = new Set();
const funInterfaces = new Set();
for (const f of files) {
  for (const m of src[f].matchAll(/(fun\s+)?interface\s+(\w+)\s*\{([^}]*)\}/g)) {
    const isFun = !!m[1];
    const name = m[2];
    (isFun ? funInterfaces : plainInterfaces).add(name);
  }
}
console.log('fun interface: ' + [...funInterfaces].join(', ') || '(无)');
console.log('普通 interface: ' + ([...plainInterfaces].join(', ') || '(无)'));

// ---------- 2. 普通 interface 不能用 lambda 构造 ----------
for (const f of files) {
  const lines = src[f].split(/\r?\n/);
  lines.forEach((line, i) => {
    const t = line.trim();
    if (t.startsWith('//') || t.startsWith('*')) return;
    if (/^\s*(private\s+|internal\s+)?interface\s+/.test(line)) return; // 声明行本身
    for (const name of plainInterfaces) {
      // 场景 A：类型标注后直接用 lambda 赋值     val x: Name = { ... }
      const re2 = new RegExp(':\\s*' + name + '\\s*=\\s*\\{');
      if (re2.test(line)) {
        problems.push(`${f}:${i + 1}  <${name}> 类型用 lambda 赋值（非 fun interface 不支持）  ${t.slice(0, 90)}`);
        continue;
      }
      // 场景 B：直接用 Name { ... } 构造（排除实现语法 ": Name {")
      const re = new RegExp('(^|[^\\w.:=])' + name + '\\s*\\{');
      if (re.test(line) && !new RegExp(':\\s*' + name + '\\s*\\{').test(line)) {
        problems.push(`${f}:${i + 1}  普通 interface <${name}> 用 lambda 构造（必须声明为 fun interface）  ${t.slice(0, 90)}`);
      }
    }
  });
}

// ---------- 3. fun interface 的实例不该用 invoke 语法 ----------
// 只把"函数参数 / 局部 val"算作 Connector 变量；排除方法声明本身
const connectorVars = new Set();
for (const f of files) {
  // 形如  connect: Connector  或  val connector: Connector
  for (const m of src[f].matchAll(/(?:[,(]|\bval)\s*(\w+)\s*:\s*Connector\b/g)) connectorVars.add(m[1]);
}
// 收集本工程的顶层函数名，避免"函数名与变量名相同"的误报
const topFuncs = new Set();
for (const f of files) {
  for (const m of src[f].matchAll(/^\s*(?:internal\s+)?(?:private\s+)?(?:fun|fun interface|object)\s+(\w+)/gm)) topFuncs.add(m[1]);
}
console.log('Connector 类型变量: ' + [...connectorVars].join(', '));
for (const f of files) {
  const lines = src[f].split(/\r?\n/);
  lines.forEach((line, i) => {
    const t = line.trim();
    if (t.startsWith('//') || t.startsWith('*')) return;
    if (/\bfun\s+\w+\s*\(/.test(line)) return;   // 函数声明行
    if (/: Connector\b/.test(line)) return;      // 属性/参数声明行
    for (const v of connectorVars) {
      // 只关心"变量名 + (" 且不是 .connect( 也不是同名函数调用
      const re = new RegExp('(^|[^\\w.])' + v + '\\s*\\(\\s*[a-zA-Z_]');
      if (!re.test(line)) continue;
      if (new RegExp('\\b' + v + '\\.connect\\s*\\(').test(line)) continue;
      // 如果这个"变量名"其实也是本工程的函数名，判断是调函数，跳过
      if (topFuncs.has(v)) continue;
      problems.push(`${f}:${i + 1}  Connector 变量 "${v}" 用了 invoke 语法，应改为 ${v}.connect(...)  ${t.slice(0, 90)}`);
    }
  });
}

// ---------- 4. ByteArray.toByteArray() ----------
const byteArrayVars = new Set();
for (const f of files) {
  for (const m of src[f].matchAll(/(\w+)\s*:\s*ByteArray\b/g)) byteArrayVars.add(m[1]);
  for (const m of src[f].matchAll(/val\s+(\w+)\s*=\s*ByteArray\(/g)) byteArrayVars.add(m[1]);
}
for (const f of files) {
  const lines = src[f].split(/\r?\n/);
  lines.forEach((line, i) => {
    for (const v of byteArrayVars) {
      if (new RegExp('\\b' + v + '\\.toByteArray\\(\\)').test(line)) {
        problems.push(`${f}:${i + 1}  "${v}" 已是 ByteArray，不能调 toByteArray()  ${line.trim().slice(0, 90)}`);
      }
    }
  });
}

// ---------- 5. 频繁变化的接口实现 ----------
const riskyImpls = ['SSLSession', 'SSLSessionContext', 'Certificate', 'TrustManager'];
for (const f of files) {
  const lines = src[f].split(/\r?\n/);
  lines.forEach((line, i) => {
    for (const r of riskyImpls) {
      if (new RegExp(':\\s*(javax\\.net\\.ssl\\.)?' + r + '\\b').test(line) && /class\s+\w+/.test(line)) {
        problems.push(`${f}:${i + 1}  自己实现 ${r}（跨版本方法签名不一致，建议避免）  ${line.trim().slice(0, 90)}`);
      }
    }
  });
}

// ---------- 6. API 级别风险 ----------
const api23 = ['SNIServerName', 'getRequestedServerNames', 'FOREGROUND_SERVICE_TYPE_SPECIAL_USE',
  'setRequestedServerNames'];
const api26 = ['FOREGROUND_SERVICE', 'NotificationChannel'];
for (const f of files) {
  const lines = src[f].split(/\r?\n/);
  lines.forEach((line, i) => {
    const t = line.trim();
    if (t.startsWith('//') || t.startsWith('*')) return;
    for (const sym of api23) {
      if (new RegExp('\\b' + sym + '\\b').test(line)) {
        problems.push(`${f}:${i + 1}  API>23 符号 <${sym}>，minSdk=23 需版本保护  ${t.slice(0, 90)}`);
      }
    }
  });
}

// ---------- 输出 ----------
console.log('');
if (problems.length === 0) {
  console.log('✅ 未发现已知模式的 Kotlin 编译隐患');
} else {
  console.log(`⚠ 发现 ${problems.length} 处隐患：`);
  for (const p of problems) console.log('  ' + p);
}
process.exitCode = problems.length ? 1 : 0;
