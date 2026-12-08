// Checks that the two hand-written TurboModule bindings agree with the TypeScript spec.
//
// Why: the spec in src/NativeTrackPlayerModule.ts is what JS calls, but two files are kept by hand
// next to it instead of being regenerated at each app build:
//   - android/src/main/jni/RNTrackPlayerSpec/RNTrackPlayerSpec-generated.cpp (the fallback JNI
//     binding the Android build copies when codegen has not produced one; it holds each method's
//     invocation kind, JNI signature and argument count);
//   - ios/RNTrackPlayer/RNTrackPlayerTurboModule.mm (the new-architecture selectors that codegen
//     calls, each forwarding to an @objc selector of the Swift module).
// When a spec method changes and one of these is left behind, the call is refused before any
// native player code runs (Android: no JNI method with that signature; iOS: no such selector).
// Unit tests of the player never see it, because they call the native code directly. This
// happened to skip(index, initialTime, playWhenReady): Android played nothing at all.
//
// What is compared, per spec method:
//   - Android: a PROMISE macro and a trailing Promise in the JNI descriptor exactly when the spec
//     returns a Promise; the JNI argument count and the methodMap_ count equal to the spec's;
//     the map entry points to the method's own host function.
//   - iOS: the category selector equals the one codegen builds from the spec's parameter names
//     (name:p2:p3:resolve:reject:, name:reject: for a Promise without arguments, name for a sync
//     method without arguments); every [self ...] forward in it names an @objc selector of
//     RNTrackPlayer.swift.
//   - Neither binding keeps a method the spec no longer has.
// Argument types are not compared; the counts and selectors are what failed on the phones.
//
// Run: yarn test:native-spec-arity (exits 1 and lists every mismatch).
const fs = require('fs');
const path = require('path');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');
const read = (relativePath) => fs.readFileSync(path.join(root, relativePath), 'utf8');
// Comments are removed first, so a commented-out binding never counts as present.
const withoutComments = (source) => source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/^\s*\/\/.*$/gm, '');

const specSource = read('src/NativeTrackPlayerModule.ts');
const androidFallback = withoutComments(
  read('android/src/main/jni/RNTrackPlayerSpec/RNTrackPlayerSpec-generated.cpp')
);
const iosTurboModule = withoutComments(read('ios/RNTrackPlayer/RNTrackPlayerTurboModule.mm'));
const swiftModule = read('ios/RNTrackPlayer/RNTrackPlayer.swift');

// RCTEventEmitter already implements these two on iOS, so the .mm does not repeat them.
const IOS_INHERITED = new Set(['addListener', 'removeListeners']);
// Category methods that belong to the TurboModule machinery, not to the spec.
const IOS_MACHINERY = new Set(['getTurboModule']);
const PROMISE_ARG = 'Lcom/facebook/react/bridge/Promise;';

const failures = [];

/** Reads every method of `interface Spec`: parameter names and whether it returns a Promise. */
function specMethods() {
  const file = ts.createSourceFile('NativeTrackPlayerModule.ts', specSource, ts.ScriptTarget.Latest, true);
  const methods = [];
  file.forEachChild((node) => {
    if (!ts.isInterfaceDeclaration(node) || node.name.text !== 'Spec') return;
    for (const member of node.members) {
      let params;
      let returnType;
      if (ts.isMethodSignature(member)) {
        params = member.parameters;
        returnType = member.type;
      } else if (ts.isPropertySignature(member) && member.type && ts.isFunctionTypeNode(member.type)) {
        params = member.type.parameters;
        returnType = member.type.type;
      } else {
        continue;
      }
      methods.push({
        name: member.name.getText(file),
        params: params.map((param) => param.name.getText(file)),
        returnsPromise: /^Promise</.test(returnType ? returnType.getText(file) : ''),
      });
    }
  });
  return methods;
}

/** Splits a JNI descriptor's arguments, or returns null when it is malformed. */
function jniArguments(descriptor) {
  const close = descriptor.indexOf(')');
  if (!descriptor.startsWith('(') || close < 0) return null;
  const body = descriptor.slice(1, close);
  const args = [];
  let i = 0;
  while (i < body.length) {
    const start = i;
    while (body[i] === '[') i += 1;
    if (body[i] === 'L') {
      const end = body.indexOf(';', i);
      if (end < 0) return null;
      i = end + 1;
    } else if ('ZBCSIJFD'.includes(body[i])) {
      i += 1;
    } else {
      return null;
    }
    args.push(body.slice(start, i));
  }
  return args;
}

/** The selector codegen asks the iOS module to implement for a spec method. */
function codegenSelector(method) {
  const pieces = method.params.map((param, index) => (index === 0 ? method.name : param));
  if (method.returnsPromise) pieces.push(pieces.length === 0 ? method.name : 'resolve', 'reject');
  return pieces.length === 0 ? method.name : `${pieces.join(':')}:`;
}

/** Reads the selector of an Objective-C method header such as `name:(T)a label:(T)b`. */
function headerSelector(header) {
  const labels = [...header.matchAll(/(\w+)\s*:\s*\([^)]*\)\s*\w+/g)].map((match) => match[1]);
  return labels.length === 0 ? header.trim().match(/^\w+/)[0] : `${labels.join(':')}:`;
}

/** Reads the selector of a message send such as `[self name:a label:b];` (whole statement, as
 * arguments like `@[]` hold brackets). */
function sendSelector(send) {
  const labels = [...send.matchAll(/(?:^|[\s\]])(\w+):/g)].map((match) => match[1]);
  return labels.length === 0 ? send.trim() : `${labels.join(':')}:`;
}

const methods = specMethods();
if (methods.length === 0) {
  failures.push('No method found in interface Spec of src/NativeTrackPlayerModule.ts.');
}
const specNames = new Set(methods.map((method) => method.name));

// iOS: every category method with its selector and its body.
const iosCategory = iosTurboModule.slice(iosTurboModule.indexOf('@implementation RNTrackPlayer (TurboModule)'));
const iosImplementations = [...iosCategory.matchAll(/\n- \([^)]*\)\s*([^{]*?)\s*\{([\s\S]*?)\n\}/g)].map(
  (match) => ({ selector: headerSelector(match[1]), body: match[2] })
);
const swiftSelectors = new Set([...swiftModule.matchAll(/@objc\(([^)]+)\)/g)].map((match) => match[1]));

for (const method of methods) {
  // Android: kind, Promise argument, argument count, map count and host function.
  const binding = androidFallback.match(
    new RegExp(`TRACK_PLAYER_(\\w+)_METHOD\\(${method.name}, "([^"]+)"\\)`)
  );
  const mapEntry = androidFallback.match(
    new RegExp(`methodMap_\\["${method.name}"\\] = MethodMetadata \\{(\\d+), (\\w+)\\}`)
  );
  if (!binding || !mapEntry) {
    failures.push(`Android fallback has no binding for ${method.name}.`);
  } else {
    const [, kind, descriptor] = binding;
    const args = jniArguments(descriptor);
    if (args === null) {
      failures.push(`Android fallback JNI signature of ${method.name} is malformed: ${descriptor}.`);
    } else {
      const endsWithPromise = args[args.length - 1] === PROMISE_ARG;
      if (method.returnsPromise !== (kind === 'PROMISE') || method.returnsPromise !== endsWithPromise) {
        failures.push(
          `Android fallback ${method.name} is bound as ${kind} with ${endsWithPromise ? '' : 'no '}Promise argument; the spec ${method.returnsPromise ? 'returns' : 'does not return'} a Promise.`
        );
      }
      const count = endsWithPromise ? args.length - 1 : args.length;
      if (count !== method.params.length) {
        failures.push(`Android fallback JNI signature of ${method.name} takes ${count} arguments, the spec ${method.params.length}.`);
      }
    }
    if (Number(mapEntry[1]) !== method.params.length) {
      failures.push(`Android fallback methodMap_ count of ${method.name} is ${mapEntry[1]}, the spec ${method.params.length}.`);
    }
    if (mapEntry[2] !== `__hostFunction_NativeTrackPlayerModuleSpecJSI_${method.name}`) {
      failures.push(`Android fallback methodMap_ entry of ${method.name} points to ${mapEntry[2]}.`);
    }
  }

  // iOS: the codegen selector, and the Swift selector it forwards to.
  if (IOS_INHERITED.has(method.name)) continue;
  const expected = codegenSelector(method);
  const implementation = iosImplementations.find((entry) => entry.selector === expected);
  if (!implementation) {
    failures.push(`iOS TurboModule category has no ${expected} (spec method ${method.name}).`);
    continue;
  }
  for (const send of implementation.body.matchAll(/\[self\s+([\s\S]+?)\];/g)) {
    const forwarded = sendSelector(send[1]);
    if (!swiftSelectors.has(forwarded)) {
      failures.push(`iOS TurboModule ${expected} forwards to ${forwarded}, which RNTrackPlayer.swift does not expose with @objc.`);
    }
  }
}

// Bindings left behind after their spec method was removed.
for (const match of androidFallback.matchAll(/methodMap_\["(\w+)"\]/g)) {
  if (!specNames.has(match[1])) failures.push(`Android fallback binds ${match[1]}, which the spec no longer has.`);
}
for (const entry of iosImplementations) {
  const name = entry.selector.split(':')[0];
  if (!specNames.has(name) && !IOS_MACHINERY.has(name)) {
    failures.push(`iOS TurboModule category implements ${entry.selector}, which the spec no longer has.`);
  }
}

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log(`Native spec bindings match src/NativeTrackPlayerModule.ts (${methods.length} methods).`);
