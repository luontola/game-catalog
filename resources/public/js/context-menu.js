import {getEntityInfo, spreadsheetCell} from './spreadsheet-dom.js'

// Context menu for spreadsheet cells
const contextMenu = document.getElementById('context-menu')
if (contextMenu) {
    // The row which was right-clicked to open the context menu
    let currentRow = null

    function openContextMenu(x, y, row) {
        currentRow = row
        contextMenu.style.left = `${x + window.scrollX}px`
        contextMenu.style.top = `${y + window.scrollY}px`
        contextMenu.classList.add('visible')
    }

    function closeContextMenu() {
        currentRow = null
        contextMenu.classList.remove('visible')
    }

    contextMenu.querySelector('#context-menu-delete').addEventListener('click', () => {
        if (!currentRow) {
            return
        }
        const {entityType, entityId} = getEntityInfo(currentRow)
        htmx.ajax('POST', `/spreadsheet/${entityType}/${entityId}/delete`, {
            target: currentRow,
            swap: 'delete'
        })
        closeContextMenu()
    })

    // Open context menu by right-clicking a table cell
    document.addEventListener('contextmenu', (e) => {
        const cell = e.target.closest(spreadsheetCell)
        if (!cell) {
            return
        }
        const row = cell.closest('tr')
        // Don't show context menu for rows in edit mode
        if (row.classList.contains('editing')) {
            return
        }
        e.preventDefault()
        openContextMenu(e.clientX, e.clientY, row)
    })

    // Close context menu by clicking outside
    document.addEventListener('click', (e) => {
        if (!contextMenu.contains(e.target)) {
            closeContextMenu()
        }
    })

    // Close context menu by pressing Escape
    document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape') {
            closeContextMenu()
        }
    })
}
