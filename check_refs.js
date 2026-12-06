// 精确版跨文件类名检查：验证本工程使用的每个"自建类型"都能找到定义。
const fs = require('fs');
const path = require('path');

const ROOT = path.join(__dirname, 'app', 'src', 'main', 'java', 'com', 'accelerator', 'android');
const files = fs.readdirSync(ROOT).filter(f => f.endsWith('.kt'));

// ---- 1. 收集本工程定义的顶层类型 ----
const defined = new Set();
for (const f of files) {
  const src = fs.readFileSync(path.join(ROOT, f), 'utf8');
  // 覆盖：object / class / interface / fun interface / data class / enum class
  const re = /^\s*(?:internal\s+|private\s+)?(?:data\s+|enum\s+|fun\s+)?(?:object|class|interface)\s+([A-Z]\w*)/gm;
  let m;
  while ((m = re.exec(src))) defined.add(m[1]);
}

// ---- 2. 框架/标准库类型（大写开头，非本工程定义的都不该被误报）----
const FRAMEWORK_LIST = [
  // Android
  'Application', 'NotificationChannel', 'NotificationManager', 'Notification', 'PendingIntent',
  'ParcelFileDescriptor', 'VpnService', 'Network', 'Build', 'Intent', 'Bundle', 'Context',
  'Socket', 'ServerSocket', 'InetAddress', 'InetSocketAddress', 'File', 'FileDescriptor',
  'FileInputStream', 'FileOutputStream', 'KeyStore', 'MessageDigest', 'Signature',
  'SecureRandom', 'BigInteger', 'Date', 'Locale', 'SimpleDateFormat', 'Executors', 'Thread',
  'AtomicBoolean', 'AtomicLong', 'AtomicInteger', 'ConcurrentHashMap', 'CountDownLatch',
  'TimeUnit', 'DataInputStream', 'DataOutputStream', 'ByteArrayOutputStream', 'DatagramPacket',
  'DatagramSocket', 'SSLContext', 'SSLSocket', 'SSLSocketFactory', 'X509Certificate',
  'PrivateKey', 'PublicKey', 'KeyPairGenerator', 'CertificateFactory', 'X500Principal',
  'Charsets', 'System', 'Exception', 'RuntimeException', 'IOException', 'SocketTimeoutException',
  'IllegalStateException', 'HttpsURLConnection', 'AppCompatActivity', 'TextView', 'WebView',
  'AlertDialog', 'Toast', 'MaterialButton', 'MaterialToolbar', 'TabLayout', 'Snackbar', 'View',
  'ViewGroup', 'LinearLayout', 'Gravity', 'NestedScrollView', 'ClipboardManager', 'ClipData',
  'Log', 'BroadcastReceiver', 'Handler', 'Looper', 'R', 'Manifest', 'Carrier',
  // Kotlin
  'StringBuilder', 'ArrayList', 'ArrayDeque', 'Map', 'MutableMap', 'HashMap', 'LinkedHashMap',
  'List', 'MutableList', 'Set', 'MutableSet', 'Array', 'Pair', 'Triple', 'String', 'Int', 'Long',
  'Boolean', 'ByteArray', 'Unit', 'Any', 'Throwable', 'Error',
  // 常量/枚举成员不算类型
];
const FRAMEWORK = new Set(FRAMEWORK_LIST);

const isConstLike = (n) => /^[A-Z0-9_]{2,}$/.test(n);
const isEnumMember = (n) => ['DEBUG', 'INFO', 'WARN', 'ERROR'].includes(n);
// Kotlin 内置注解
const ANNOTATIONS = new Set(['Suppress', 'Throws', 'Deprecated', 'Volatile', 'JvmStatic',
  'JvmField', 'Synchronized', 'JvmOverloads', 'OptIn', 'RequiresApi', 'SuppressLint', 'Keep']);

const problems = [];
for (const f of files) {
  const lines = fs.readFileSync(path.join(ROOT, f), 'utf8').split(/\r?\n/);
  lines.forEach((line, i) => {
    const t = line.trim();
    if (t.startsWith('//') || t.startsWith('*') || t.startsWith('/*') || t.startsWith('import ')) return;
    const code = line.replace(/"[^"\\]*"/g, '""');
    const re = /(?<![\w.$])([A-Z][A-Za-z0-9_]*)(?=\s*[.(<]|(?:\s*\?\s*)?$|,|\))/g;
    let m;
    while ((m = re.exec(code))) {
      const n = m[1];
      if (isConstLike(n) || isEnumMember(n)) continue;
      if (ANNOTATIONS.has(n)) continue;
      if (FRAMEWORK.has(n)) continue;
      if (defined.has(n)) continue;
      problems.push(f + ':' + (i + 1) + '  未定义 <' + n + '>   ' + t.slice(0, 100));
    }
  });
}

console.log('工程自定义顶层类型：' + defined.size + ' 个');
console.log('排除的框架类型：' + FRAMEWORK.size + ' 个');
if (problems.length === 0) {
  console.log('✅ 未发现跨文件未定义的类型引用');
} else {
  console.log('⚠ 可疑引用 ' + problems.length + ' 处：');
  problems.forEach(p => console.log('  ' + p));
}
console.log('\n工程定义的类型：');
console.log('  ' + [...defined].sort().join(', '));
