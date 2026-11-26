// The modules add event listeners to the document when they are imported.
// Listeners for the same event run in the order they were added, so this
// import order is part of the behavior. For example, the spreadsheet's
// keydown listener must run before the reference picker's keydown listener.
// A module runs after the modules which it imports, so reference-picker.js
// runs before errors.js also if errors.js is imported first.
// htmx is first, so that its listeners run before ours, and it sets window.htmx.
// dist/htmx.esm.js from the htmx.org npm package
import './js/vendor/htmx-4.0.2.esm.js'
import './js/edit-mode.js'
import './js/keyboard-navigation.js'
import './js/history-focus.js'
import './js/reference-picker.js'
import './js/errors.js'
import './js/auto-attributes.js'
import './js/context-menu.js'
