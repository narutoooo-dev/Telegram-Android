package org.telegram.ui.Components.ListView;

import android.util.Log;

import androidx.recyclerview.widget.DiffUtil;

import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;

public abstract class AdapterWithDiffUtils extends RecyclerListView.SelectionAdapter {

    DiffUtilsCallback callback = new DiffUtilsCallback();

    public void setItems(ArrayList<? extends Item> oldItems, ArrayList<? extends Item> newItems) {
        // Snapshot both lists: callers (UniversalAdapter) reuse the
        // same ArrayList instances for the next update, and a nested
        // update during dispatch must not mutate the lists DiffUtil
        // is still reading (that produced null elements and an NPE
        // in areContentsTheSame on the channels search tab).
        callback.setItems(snapshot(oldItems), snapshot(newItems));
        DiffUtil.calculateDiff(callback).dispatchUpdatesTo(this);
    }

    private static ArrayList<Item> snapshot(ArrayList<? extends Item> items) {
        ArrayList<Item> copy = new ArrayList<>();
        if (items != null) {
            for (Item item : items) {
                if (item != null) {
                    copy.add(item);
                } else {
                    Log.e("AdapterWithDiffUtils", "null item dropped from diff list");
                }
            }
        }
        return copy;
    }

    public static abstract class Item {
        public int viewType;
        public boolean selectable;

        public Item(int viewType, boolean selectable) {
            this.viewType = viewType;
            this.selectable = selectable;
        }

        boolean compare(Item item) {
            if (item == null || viewType != item.viewType) {
                return false;
            }
            return this.equals(item);
        }

        boolean compareContents(Item item) {
            if (item == null || viewType != item.viewType) {
                return false;
            }
            return this.contentsEquals(item);
        }

        protected boolean contentsEquals(Item item) {
            return false;
        }
    }

    private class DiffUtilsCallback extends DiffUtil.Callback {

        ArrayList<? extends Item> oldItems;
        ArrayList<? extends Item> newItems;

        public void setItems(ArrayList<? extends Item> oldItems, ArrayList<? extends Item> newItems) {
            this.oldItems = oldItems;
            this.newItems = newItems;
        }

        @Override
        public int getOldListSize() {
            return oldItems == null ? 0 : oldItems.size();
        }

        @Override
        public int getNewListSize() {
            return newItems == null ? 0 : newItems.size();
        }

        @Override
        public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {
            return oldItems.get(oldItemPosition).compare(newItems.get(newItemPosition));
        }

        @Override
        public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
            return oldItems.get(oldItemPosition).compareContents(newItems.get(newItemPosition));
        }
    }
}

