/**
 * Mauna's one seam onto speech engines. The protocol layer speaks only to {@link
 * org.fornax4j.mauna.engine.VoiceEngines}; whether the models behind it are a Fornax4j server's own (Mauna as
 * its plugin) or opened in-process by Mauna on its own is decided where Mauna is wired up, not here.
 */
package org.fornax4j.mauna.engine;
