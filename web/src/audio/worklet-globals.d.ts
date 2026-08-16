/**
 * Ambient declarations for the AudioWorkletGlobalScope.
 *
 * TypeScript's DOM library describes the *main thread* view of Web Audio, so
 * the globals available inside a worklet — `AudioWorkletProcessor`,
 * `registerProcessor`, `sampleRate` — are not declared anywhere. These are the
 * minimum needed by `echo-processor.ts`, typed to the spec rather than widened
 * to `any`, so mistakes in the processor are still caught at compile time.
 */

interface AudioWorkletNodeOptions {
  processorOptions?: unknown;
}

declare class AudioWorkletProcessor {
  readonly port: MessagePort;
  constructor(options?: AudioWorkletNodeOptions);
}

declare function registerProcessor(
  name: string,
  processorCtor: new (options?: AudioWorkletNodeOptions) => AudioWorkletProcessor,
): void;

/** The context's sample rate, injected into the worklet scope. */
declare const sampleRate: number;
