<h1 align="center">Huygens</h1>

<p align="center">
  <strong>A Jakarta Concurrency 3.1 provider without a container</strong><br>
  Context service, managed executor services and managed thread factories | JDK 25 | Java Modules | Virtual Threads
</p>

---

## What is Huygens?

Huygens is an implementation of [Jakarta Concurrency 3.1](https://jakarta.ee/specifications/concurrency/3.1/)
for the [Vidocq](https://codefloe.com/Vidocq/vidocq) ecosystem. It provides the
`ContextService`, `ManagedExecutorService` and `ManagedThreadFactory` of the specification
outside a container: an application creates them in code, through `Huygens`, and the thread
contexts (transaction, security, remaining) are propagated when a task changes thread.

### Why the name Huygens?

Every brick of Vidocq carries the name of someone whose work resembles its own.
**Christiaan Huygens** built the first pendulum clock: a regulated, measurable motion,
passing from one element to the next with its context kept. That is what a managed
executor does: hand a task to another thread without losing what the submitting thread
was doing.

## Status

🚧 **In development, not released.** No artifact is published. The public types are
scaffolded; the factories throw `UnsupportedOperationException` until the implementation
landers.

## Layout

```
huygens/
├── huygens-core    The provider: Huygens entry point, settings, SPI for generated code
```

## License

[EPL-2.0 OR EUPL-1.2 OR GPL-2.0-or-later](LICENSE), at your option.
