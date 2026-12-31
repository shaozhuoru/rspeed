package com.shaozhuoru.rspeed

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.shaozhuoru.rspeed.car.CarFragment
import com.shaozhuoru.rspeed.lap.LapFragment
import com.shaozhuoru.rspeed.motor.MotorFragment

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val pager = findViewById<ViewPager2>(R.id.pager)
        pager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = 3
            override fun createFragment(position: Int) = when (position) {
                0 -> MotorFragment()
                1 -> CarFragment()
                else -> LapFragment()
            }
        }

        val tabs = findViewById<TabLayout>(R.id.tabs)
        TabLayoutMediator(tabs, pager) { tab, position ->
            tab.text = getString(
                when (position) {
                    0 -> R.string.tab_motor
                    1 -> R.string.tab_car
                    else -> R.string.tab_lap
                }
            )
        }.attach()
    }
}