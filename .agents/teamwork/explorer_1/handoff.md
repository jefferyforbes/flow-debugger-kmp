# Handoff Report: FlowDebugger.kt Concurrency Violation

## Observation
- **File**: `flow-debugger/src/androidMain/kotlin/com/jefferyforbes/flowdebugger/FlowDebugger.kt`
- **Violation**: The `loadInitialManifestAsync` function (lines 111-124) contains a `synchronized(FlowDebuggerController)` block (lines 114-123) that wraps a `withContext(mainDispatcher)` call (lines 118-122).
- **Audit Findings**: "Found a critical concurrency violation in FlowDebugger.kt: loadInitialManifestAsync uses a synchronized block containing a withContext suspend call, which is a major anti-pattern that can lead to thread blocking and deadlocks."

## Logic Chain
1.  **Anti-pattern**: Using `synchronized` in Kotlin coroutines is dangerous because it blocks the underlying thread.
2.  **Suspending inside a Block**: Calling a suspending function (`withContext`) inside a `synchronized` block is a major anti-pattern. If the thread is blocked, and the coroutine suspended is waiting for that same thread (or a resource on it), a deadlock can occur.
3.  **Correct Pattern**: In Kotlin Coroutines, `kotlinx.coroutines.sync.Mutex` is designed to be used in place of `synchronized` for protecting critical sections that may suspend. `Mutex.withLock { ... }` is the standard non-blocking alternative.

## Caveats
- I have not investigated `FlowDebuggerController`'s internal implementation to ensure all other access points also use this same `Mutex`.
- I have not tested the performance impact of `Mutex` vs. `synchronized` for this specific controller.

## Conclusion
- **Recommendation**: Replace `synchronized(FlowDebuggerController)` with a `Mutex` from `kotlinx.coroutines.sync.Mutex`.
- **Implementation sketch**:
  ```kotlin
  // In FlowDebugger.kt or FlowDebuggerController.kt
  private val mutex = Mutex()
  
  // In loadInitialManifestAsync:
  mutex.withLock {
      if (FlowDebuggerController.hasExplicitHotReload) return@withLock
      
      val parsed = FlowDebuggerController.parseAndValidateManifest(rawJson) ?: return@withLock
      withContext(mainDispatcher) {
          if (!FlowDebuggerController.hasExplicitHotReload) {
              FlowDebuggerController.applyManifest(parsed)
          }
      }
  }
  ```

## Verification Method
- **Static Analysis**: Verify that no `synchronized` blocks remain in `FlowDebugger.kt`.
- **Unit Test**: Author a test in `commonTest` that simulates concurrent access to `loadInitialManifestAsync` and asserts that the `applyManifest` calls are sequential and that the coroutine is non-blocking (verified by checking thread behavior if possible, or using `runTest` which should fail if a thread-blocking operation is detected).
