package me.capcom.smsgateway.ui

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import me.capcom.smsgateway.R
import me.capcom.smsgateway.databinding.FragmentHolderBinding

class HolderFragment : Fragment() {
    private var _binding: FragmentHolderBinding? = null
    private val binding get() = _binding!!

    override fun onAttach(context: Context) {
        super.onAttach(context)
        parentFragmentManager.commit {
            setPrimaryNavigationFragment(this@HolderFragment)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHolderBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.buttonOutgoing.setOnClickListener {
            selectOutgoing()
        }

        binding.buttonIncoming.setOnClickListener {
            selectIncoming()
        }

        if (savedInstanceState == null) {
            selectOutgoing()
        }
    }

    private fun selectOutgoing() {
        binding.buttonOutgoing.isEnabled = false
        binding.buttonIncoming.isEnabled = true

        childFragmentManager.commit {
            replace(R.id.rootLayout, MessagesListFragment.newInstance())
        }
    }

    private fun selectIncoming() {
        binding.buttonOutgoing.isEnabled = true
        binding.buttonIncoming.isEnabled = false

        childFragmentManager.commit {
            replace(R.id.rootLayout, IncomingMessagesListFragment.newInstance())
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        fun newInstance() = HolderFragment()
    }
}
