import {rowQueueRequest, spreadsheetRow} from './spreadsheet-dom.js'

// Reference editor: its buttons and the picker's options have htmx attributes.
// When clicked, the server saves the row and renders the editor's content again.
// Their requests go through the queue of the row's form (hx-sync), so that
// the responses arrive in the same order as the user's actions.

document.addEventListener('htmx:config:request', (e) => {
    if (!e.target.matches?.(rowQueueRequest)) {
        return
    }
    if (e.target.closest(spreadsheetRow)?.dataset.exiting === 'true') {
        // This request would replace the request for exiting edit mode, if it is waiting in the queue
        e.preventDefault()
        return
    }
    const pill = e.target.closest('[reference-item]')
    if (pill) {
        // The reference is being removed. The user's next actions must not send
        // it to the server again, because that would add the reference back.
        pill.dataset.busy = 'true'
        pill.querySelector('input').disabled = true
    }
    const dialog = e.target.closest('.reference-picker')
    if (dialog) {
        if (isBusy(dialog)) {
            // Only one pick
            e.preventDefault()
            return
        }
        // The server's response to a pick has no picker, which closes the picker.
        // Until then the picker stays open and busy: it blocks the other changes to the row,
        // which could replace this request when it is waiting in the queue.
        dialog.dataset.busy = 'true'
    }
})

// Reference picker: a dialog for searching the target collection.
// The server adds the picker to the editor's content with the first search
// results, and the picker's auto-show-modal attribute opens it.

export function closeReferencePicker(dialog) {
    const editor = dialog.closest('.reference-editor')
    // The picker is used only once. Removing an open dialog also closes it.
    dialog.remove()
    editor?.querySelector('[editor-entry-point]').focus()
}

const pickerOption = '.reference-results tbody tr, .reference-results .reference-create'

function pickerOptions(dialog) {
    return Array.from(dialog.querySelectorAll(pickerOption))
}

function highlightPickerOption(dialog, option) {
    for (const o of pickerOptions(dialog)) {
        o.classList.toggle('highlighted', o === option)
    }
    option?.scrollIntoView({block: 'nearest'})
}

function highlightedPickerOption(dialog) {
    return dialog.querySelector('.reference-results .highlighted')
}

function isBusy(element) {
    return element.dataset.busy === 'true'
}

document.addEventListener('click', (e) => {
    const dialog = e.target.closest('.reference-picker')
    if (!dialog || isBusy(dialog)) {
        return
    }
    if (e.target === dialog || e.target.closest('.reference-picker-close')) {
        // The dialog has no padding, so only clicks on the backdrop target it
        closeReferencePicker(dialog)
    }
})

document.addEventListener('keydown', (e) => {
    const dialog = e.target.closest('.reference-picker')
    if (!dialog) {
        return
    }
    if (isBusy(dialog)) {
        // Also Escape must not close the picker
        e.preventDefault()
        return
    }
    const options = pickerOptions(dialog)
    const index = options.indexOf(highlightedPickerOption(dialog))
    if (e.key === 'ArrowDown') {
        highlightPickerOption(dialog, options[Math.min(index + 1, options.length - 1)])
        e.preventDefault()
    } else if (e.key === 'ArrowUp') {
        highlightPickerOption(dialog, options[Math.max(index - 1, 0)])
        e.preventDefault()
    } else if (e.key === 'Enter') {
        // The option's htmx attributes make the request
        highlightedPickerOption(dialog)?.click()
        e.preventDefault()
    } else if (e.key === 'Escape') {
        // The browser's own closing would return the focus to the element which had it
        // before the picker was opened, and the server has replaced that element
        closeReferencePicker(dialog)
        e.preventDefault()
    }
})

// The browser can close the dialog also in other ways than the Escape key.
// The cancel and close events don't bubble, so they must be captured.
document.addEventListener('cancel', (e) => {
    if (e.target.matches?.('.reference-picker') && isBusy(e.target)) {
        e.preventDefault()
    }
}, {capture: true})

document.addEventListener('close', (e) => {
    if (e.target.matches?.('.reference-picker')) {
        closeReferencePicker(e.target)
    }
}, {capture: true})

// Clicking the picker's non-focusable content would move the focus out of the row
document.addEventListener('mousedown', (e) => {
    if (e.target.closest('.reference-picker') && !e.target.matches('input')) {
        e.preventDefault()
    }
})
