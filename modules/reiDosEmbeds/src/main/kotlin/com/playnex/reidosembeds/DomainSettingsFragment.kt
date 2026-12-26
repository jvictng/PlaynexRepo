package com.playnex.reidosembeds

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ListView
import com.google.android.material.bottomsheet.BottomSheetDialogFragment

class DomainSettingsFragment : BottomSheetDialogFragment() {
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View? {
        val view = inflater.inflate(android.R.layout.simple_list_item_1, container, false)
        val listView = view.findViewById<ListView>(android.R.id.list)
        val adapter = ArrayAdapter<String>(requireContext(), android.R.layout.simple_list_item_1, EMBED_DOMAINS)
        listView.adapter = adapter

        listView.setOnItemClickListener { _, _, position, _ ->
            val selected = EMBED_DOMAINS[position]
            DomainPrefs.saveSelectedDomain(selected)
            dismiss()
        }

        return view
    }
}
