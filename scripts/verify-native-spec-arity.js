// Checks that the two hand-written TurboModule bindings agree with the TypeScript spec on how many
// arguments every method takes.
//
// Why: the spec in src/NativeTrackPlayerModule.ts is what JS calls, but two files are kept by hand
// next to it instead of being regenerated at each app build:
//   - android/src/main/jni/RNTrackPlayerSpec/RNTrackPlayerSpec-generated.cpp (the fallback JNI
//     binding the Android build copies when codegen has not produced one; it holds each method's
//     JNI signature and argument count);
//   - ios/RNTrackPlayer/RNTrackPlayerTurboModule.mm (the new-architecture selectors that forward
//     to the Swift module).
// When a spec method gains an argument and one of these is left behind, the call is refused before
// any native player code runs (Android: no JNI method with that signature; iOS: the extra
// argument is dropped or the selector is missing). Unit tests of the player never see it, because
// they call the native code directly. This happened to skip(index, initialTime, playWhenReady):
// Android played nothing at all.
//
// Run: node scripts/verify-native-spec-arity.js (exits 1 and lists every mismatch).
const fs = require('fs');
const path = require('path');
const ts = require('typescript');

const root = path.resolve(__dirname, '..');
const read = (relativePath) => fs.readFileSync(path.join(root, relativePath), 'utf8');

const specSource = read('src/NativeTrackPlayerModule.ts');
const androidFallback = read('android/src/main/jni/RNTrackPlayerSpec/RNTrackPlayerSpec-generated.cpp');
const iosTurboModule = read('ios/RNTrackPlayer/RNTrackPlayerTurboModule.mm');

// RCTEventEmitter already implements these two on iOS, so the .mm does not repeat them.
const IOS_INHERITED = new Set(['addListener', 'removeListeners']);

/** Reads every method of `interface Spec` with its argument count and whether it returns a Promise. */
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
      const returnsPromise = /^Promise</.test(returnType ? returnType.getText(file) : '');
      methods.push({ name: member.name.getText(file), arity: params.length, returnsPromise });
    }
  });
  return methods;
}

/** Counts the arguments in a JNI method descriptor, leaving out the trailing Promise. */
function jniArgumentCount(descriptor) {
  const args = descriptor.slice(1, descriptor.indexOf(')'));
  let count = 0;
  for (let i = 0; i < args.length; i += 1) {
    while (args[i] === '[') i += 1;
    if (args[i] === 'L') i = args.indexOf(';', i);
    count += 1;
  }
  return descriptor.includes('Lcom/facebook/react/bridge/Promise;') ? count - 1 : count;
}

const failures = [];
const iosCategory = iosTurboModule.slice(iosTurboModule.indexOf('@implementation RNTrackPlayer (TurboModule)'));

for (const method of specMethods()) {
  // Android: the JNI signature and the methodMap_ count must both match the spec.
  const signature = androidFallback.match(
    new RegExp(`TRACK_PLAYER_\\w+_METHOD\\(${method.name}, "([^"]+)"\\)`)
  );
  const mapEntry = androidFallback.match(new RegExp(`methodMap_\\["${method.name}"\\] = MethodMetadata \\{(\\d+),`));
  if (!signature || !mapEntry) {
    failures.push(`Android fallback has no binding for ${method.name}.`);
  } else {
    if (jniArgumentCount(signature[1]) !== method.arity) {
      failures.push(`Android fallback JNI signature of ${method.name} takes ${jniArgumentCount(signature[1])} arguments, the spec ${method.arity}.`);
    }
    if (Number(mapEntry[1]) !== method.arity) {
      failures.push(`Android fallback methodMap_ count of ${method.name} is ${mapEntry[1]}, the spec ${method.arity}.`);
    }
  }

  // iOS: the codegen selector has one piece per argument, plus resolve: and reject: for a Promise.
  if (IOS_INHERITED.has(method.name)) continue;
  const implementation = iosCategory.match(new RegExp(`\\n- \\([^)]*\\)${method.name}(\\b[^{]*)\\{`));
  if (!implementation) {
    failures.push(`iOS TurboModule category has no ${method.name}.`);
    continue;
  }
  const pieces = (implementation[1].match(/:/g) || []).length;
  const expected = method.arity + (method.returnsPromise ? 2 : 0);
  if (pieces !== expected) {
    failures.push(`iOS TurboModule ${method.name} selector takes ${pieces} arguments, the spec needs ${expected}.`);
  }
}

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}
console.log('Native spec bindings match src/NativeTrackPlayerModule.ts.');
