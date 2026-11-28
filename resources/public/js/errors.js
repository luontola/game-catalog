import {rowQueueRequest, spreadsheetRow} from './spreadsheet-dom.js'
import {closeReferencePicker} from './reference-picker.js'

// Failed requests show an error message in the status bar. When the request
// was from a row's form, the row is marked as not saved and it stays in edit
// mode, so that the user's changes are not lost and saving can be retried.

const statusBar = document.querySelector('.status-bar')
const rowWithSaveError = `${spreadsheetRow}[data-save-error]`

function showError(message) {
    if (!statusBar) {
        alert(message)
        return
    }
    statusBar.querySelector('.status-bar-message').textContent = message
    statusBar.hidden = false
}

function hideError() {
    statusBar.hidden = true
    statusBar.querySelector('.status-bar-message').textContent = ''
}

statusBar?.querySelector('.status-bar-close').addEventListener('click', hideError)

// Closing the error message must not exit edit mode
document.addEventListener('mousedown', (e) => {
    if (e.target.closest('.status-bar-close')) {
        e.preventDefault()
    }
})

// The row which the request saves, if any
function requestingRow(e) {
    if (e.target.matches?.(`form, ${rowQueueRequest}`)) {
        return e.target.closest(`${spreadsheetRow}.editing`)
    }
}

function requestFailed(e, message) {
    const row = requestingRow(e)
    if (row) {
        row.dataset.saveError = 'true'
        // Exiting edit mode failed, so let the user try it again
        delete row.dataset.exiting
        for (const element of row.querySelectorAll('[data-busy]')) {
            delete element.dataset.busy
        }
        // The references which were being removed are not removed
        for (const input of row.querySelectorAll('[reference-item] > input:disabled')) {
            input.disabled = false
        }
        // The picker would hide the error message, and the pick did not succeed
        const dialog = row.querySelector('.reference-picker')
        if (dialog) {
            closeReferencePicker(dialog)
        }
    }
    showError(message)
}

document.addEventListener('htmx:response:error', (e) => {
    const ctx = e.detail.ctx
    // htmx swaps also error responses, which would for example replace the row with the error message
    ctx.swap = 'none'
    // Not an error, but a question to the user, which context-menu.js asks
    if (ctx.response.headers.get('Confirm-Delete') === 'true') {
        return
    }
    // Our backend's error messages are plain text. Other errors could be anything, for example a stack trace.
    const contentType = ctx.response.headers.get('content-type') ?? ''
    const message = contentType.startsWith('text/plain') && ctx.text.trim() !== ''
        ? ctx.text
        : `Request failed (status ${ctx.response.status})`
    requestFailed(e, message)
})

document.addEventListener('htmx:error', (e) => {
    const {ctx, error} = e.detail
    if (!ctx) {
        // Not about a request
        return
    }
    const message = ctx.response
        ? `Request failed (${error})`
        : 'Could not reach the server'
    requestFailed(e, requestingRow(e) ? `${message}. The row is not saved.` : message)
})

// A successful request from a row's form means that the row is now saved
document.addEventListener('htmx:after:request', (e) => {
    const row = requestingRow(e)
    if (row?.dataset.saveError && e.detail.ctx.response.status < 400) {
        delete row.dataset.saveError
        if (!document.querySelector(rowWithSaveError)) {
            hideError()
        }
    }
})
