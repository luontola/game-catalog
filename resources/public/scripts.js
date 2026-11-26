// The modules add event listeners when they are imported.
// - The listeners shouldn't depend on the import order: they handle different
//   events, keys or elements.
// - When a listener must run before or after another one, don't rely on the
//   import order, but for example use the capture phase or a window listener.
// - htmx is first, so that window.htmx exists before the other modules run.
import './js/vendor/htmx-4.0.2.esm.js' // htmx.esm.js from https://four.htmx.org/docs/#downloadingvendoring-htmx
import './js/auto-attributes.js'
import './js/context-menu.js'
import './js/edit-mode.js'
import './js/errors.js'
import './js/history-focus.js'
import './js/keyboard-navigation.js'
import './js/multiselect.js'
import './js/reference-picker.js'
